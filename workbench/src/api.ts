import type {
  CreatedSource,
  CreatedTarget,
  DiagnosisRun,
  DiagnosisView,
  EventDetailResponse,
  EventPage,
  LoginResponse,
  Overview,
  ReplayBatch,
  ReplayPreview,
  RetryResult,
  Rule,
  RulePreview,
  Source,
  Target,
  User,
} from './types'

const TOKEN_KEY = 'eventflow.token'
const TIMEOUT_MS = 30_000

export class ApiError extends Error {
  readonly status: number
  readonly code: string
  readonly network: boolean

  constructor(status: number, code: string, message: string) {
    super(message)
    this.name = 'ApiError'
    this.status = status
    this.code = code
    this.network = status === 0
  }

  /** A write that may or may not have landed: no response came back, or a gateway gave up. */
  get unknown(): boolean {
    return this.status === 0 || this.status === 502 || this.status === 504
  }
}

let token: string | null = sessionStorage.getItem(TOKEN_KEY)

export function getToken(): string | null {
  return token
}

export function setToken(value: string | null): void {
  token = value
  if (value) {
    sessionStorage.setItem(TOKEN_KEY, value)
  } else {
    sessionStorage.removeItem(TOKEN_KEY)
  }
}

/** Fired when the server rejects the token, so the shell can return to the login screen. */
export const UNAUTHORIZED_EVENT = 'eventflow:unauthorized'

function abortError(): DOMException {
  return new DOMException('The request was cancelled', 'AbortError')
}

/**
 * Sends one request and turns every failure into an {@link ApiError}.
 *
 * <p>The distinction the screens depend on: 401 means the session is gone and the shell must sign
 * out; 403 means the session is fine and the role is not; 0 means nothing was heard and the answer
 * is unknown. Those three cannot be collapsed into "request failed" without lying to somebody.</p>
 */
async function send<T>(path: string, init: RequestInit, signal: AbortSignal): Promise<T> {
  const headers = new Headers(init.headers)
  if (init.body !== undefined) headers.set('Content-Type', 'application/json')
  if (token) headers.set('Authorization', `Bearer ${token}`)
  headers.set('Accept', 'application/json')

  const controller = new AbortController()
  // A request that never answers is indistinguishable from a hung network; say so instead of
  // leaving a spinner on screen until the user reloads.
  const timeout = window.setTimeout(() => controller.abort(), TIMEOUT_MS)
  const onAbort = () => controller.abort()
  signal.addEventListener('abort', onAbort, { once: true })

  let response: Response
  try {
    response = await fetch(path, { ...init, headers, signal: controller.signal })
  } catch (error) {
    if ((error as Error).name === 'AbortError') {
      // The caller cancelled (page change, sign out) or the timeout fired. Both are reported, and
      // the caller decides whether to show them; a cancelled request is not an error on screen.
      throw signal.aborted ? abortError() : new ApiError(0, 'timeout', 'The request took too long')
    }
    throw new ApiError(0, 'network_error', 'Cannot reach the EventFlow API')
  } finally {
    window.clearTimeout(timeout)
    signal.removeEventListener('abort', onAbort)
  }

  if (response.status === 401 && !path.startsWith('/api/auth/login')) {
    // The token is dead. Clear it here so no other request is sent with it, then let the shell
    // unwind; the login screen is the only place that can fix this.
    setToken(null)
    window.dispatchEvent(new Event(UNAUTHORIZED_EVENT))
  }

  if (!response.ok) {
    let code = `http_${response.status}`
    let message = response.statusText || 'Request failed'
    try {
      const body = (await response.json()) as { error?: string; detail?: string; message?: string }
      code = body.error ?? code
      message = body.detail ?? body.message ?? message
    } catch {
      // A non-JSON body is still an error; the status text is all there is.
    }
    throw new ApiError(response.status, code, message)
  }

  if (response.status === 204) return undefined as T
  const text = await response.text()
  return (text ? JSON.parse(text) : undefined) as T
}

interface Inflight {
  controller: AbortController
  promise: Promise<unknown>
  waiters: number
  settled: boolean
}

const inflight = new Map<string, Inflight>()

/**
 * Reads that two components asked for at the same time share one request.
 *
 * <p>The shell mounts two panels that both want the overview; a page restored from a link fetches
 * the event twice while React re-runs the effect. Those are the same question, so they get the same
 * answer. A caller that cancels stops waiting, and the request is only aborted when nobody is left
 * waiting for it.</p>
 */
function sharedGet<T>(path: string, signal?: AbortSignal): Promise<T> {
  const key = `${token ?? 'anonymous'} ${path}`
  let entry = inflight.get(key)
  if (!entry) {
    const controller = new AbortController()
    const created: Inflight = {
      controller,
      waiters: 0,
      settled: false,
      promise: Promise.resolve(),
    }
    created.promise = send<unknown>(path, { method: 'GET' }, controller.signal).then(
      (value) => {
        created.settled = true
        return value
      },
      (error) => {
        created.settled = true
        throw error
      },
    )
    // Nobody may be waiting by the time this settles; the rejection is delivered to the waiters.
    created.promise.catch(() => {}).finally(() => {
      if (inflight.get(key) === created) inflight.delete(key)
    })
    inflight.set(key, created)
    entry = created
  }

  const current = entry
  current.waiters += 1

  return new Promise<T>((resolve, reject) => {
    let released = false
    const release = () => {
      if (released) return
      released = true
      current.waiters -= 1
      if (current.waiters <= 0 && !current.settled) current.controller.abort()
    }

    if (signal) {
      if (signal.aborted) {
        release()
        reject(abortError())
        return
      }
      signal.addEventListener(
        'abort',
        () => {
          release()
          reject(abortError())
        },
        { once: true },
      )
    }

    current.promise.then(
      (value) => {
        release()
        resolve(value as T)
      },
      (error) => {
        release()
        reject(error)
      },
    )
  })
}

function write<T>(path: string, method: 'POST' | 'PUT', body?: unknown, signal?: AbortSignal): Promise<T> {
  const controller = new AbortController()
  if (signal) {
    if (signal.aborted) return Promise.reject(abortError())
    signal.addEventListener('abort', () => controller.abort(), { once: true })
  }
  return send<T>(path, { method, body: body === undefined ? undefined : JSON.stringify(body) }, controller.signal)
}

export interface EventQuery {
  sourceKey?: string
  eventType?: string
  status?: string
  before?: string | null
  limit?: number
}

export interface RuleInput {
  name: string
  priority: number
  enabled?: boolean
  matchSourceId: string | null
  matchEventType: string | null
  matchPayload: Record<string, string> | null
  targetKey: string
}

export const api = {
  login(username: string, password: string, signal?: AbortSignal): Promise<LoginResponse> {
    return write<LoginResponse>('/api/auth/login', 'POST', { username, password }, signal)
  },

  me(signal?: AbortSignal): Promise<User> {
    return sharedGet<User>('/api/auth/me', signal)
  },

  overview(signal?: AbortSignal): Promise<Overview> {
    return sharedGet<Overview>('/api/overview', signal)
  },

  events(params: EventQuery, signal?: AbortSignal): Promise<EventPage> {
    const search = new URLSearchParams()
    if (params.sourceKey) search.set('sourceKey', params.sourceKey)
    if (params.eventType) search.set('eventType', params.eventType)
    if (params.status) search.set('status', params.status)
    if (params.before) search.set('before', params.before)
    search.set('limit', String(params.limit ?? 25))
    return sharedGet<EventPage>(`/api/events?${search.toString()}`, signal)
  },

  event(id: string, signal?: AbortSignal): Promise<EventDetailResponse> {
    return sharedGet<EventDetailResponse>(`/api/events/${id}`, signal)
  },

  sources(signal?: AbortSignal): Promise<Source[]> {
    return sharedGet<Source[]>('/api/sources', signal)
  },

  createSource(
    body: {
      sourceKey: string
      name: string
      adapter: string
      timestampToleranceSeconds?: number
      dedupWindowHours?: number
      maxPayloadBytes?: number
    },
    signal?: AbortSignal,
  ): Promise<CreatedSource> {
    return write<CreatedSource>('/api/sources', 'POST', body, signal)
  },

  targets(signal?: AbortSignal): Promise<Target[]> {
    return sharedGet<Target[]>('/api/targets', signal)
  },

  createTarget(
    body: {
      targetKey: string
      name: string
      url: string
      maxAttempts: number
      timeoutMs: number
      maxConcurrency?: number
      bodyMode?: 'ENVELOPE' | 'PAYLOAD'
      authHeaderName?: string | null
      authHeaderValue?: string | null
    },
    signal?: AbortSignal,
  ): Promise<CreatedTarget> {
    return write<CreatedTarget>('/api/targets', 'POST', body, signal)
  },

  setTargetEnabled(targetKey: string, enabled: boolean, signal?: AbortSignal): Promise<void> {
    return write<void>(
      `/api/targets/${encodeURIComponent(targetKey)}/enabled`,
      'POST',
      { enabled },
      signal,
    )
  },

  rules(signal?: AbortSignal): Promise<Rule[]> {
    return sharedGet<Rule[]>('/api/rules', signal)
  },

  createRule(body: RuleInput, signal?: AbortSignal): Promise<Rule> {
    return write<Rule>('/api/rules', 'POST', body, signal)
  },

  /** Sends every field: the server writes what it receives, so a partial body resets the rest. */
  updateRule(id: string, body: RuleInput, signal?: AbortSignal): Promise<{ id: string; version: number }> {
    return write<{ id: string; version: number }>(`/api/rules/${id}`, 'PUT', body, signal)
  },

  /** Evaluates the saved, enabled rules — never the unsaved form. */
  previewRules(
    body: { sourceKey?: string; eventType?: string; payload?: unknown },
    signal?: AbortSignal,
  ): Promise<RulePreview> {
    return write<RulePreview>('/api/rules/preview', 'POST', body, signal)
  },

  retryDelivery(id: string, reason: string, signal?: AbortSignal): Promise<RetryResult> {
    return write<RetryResult>(`/api/deliveries/${id}/retry`, 'POST', { reason }, signal)
  },

  replayPreview(id: string, signal?: AbortSignal): Promise<ReplayPreview> {
    return sharedGet<ReplayPreview>(`/api/events/${id}/replay-preview`, signal)
  },

  replay(
    id: string,
    reason: string,
    idempotencyKey: string,
    signal?: AbortSignal,
  ): Promise<ReplayBatch> {
    return write<ReplayBatch>(`/api/events/${id}/replay`, 'POST', { reason, idempotencyKey }, signal)
  },

  /** Queues a diagnosis. 202 comes back with the run to watch, not with the report. */
  requestDiagnosis(eventId: string, signal?: AbortSignal): Promise<DiagnosisRun> {
    return write<DiagnosisRun>(`/api/events/${eventId}/diagnoses`, 'POST', undefined, signal)
  },

  diagnoses(eventId: string, signal?: AbortSignal): Promise<DiagnosisRun[]> {
    return sharedGet<DiagnosisRun[]>(`/api/events/${eventId}/diagnoses`, signal)
  },

  diagnosis(id: string, signal?: AbortSignal): Promise<DiagnosisView> {
    return sharedGet<DiagnosisView>(`/api/diagnoses/${id}`, signal)
  },
}
