import { useCallback, useEffect, useRef, useState } from 'react'

/**
 * The request states the screens actually distinguish.
 *
 * <p>`loading` is "there is nothing to show yet"; `refreshing` is "there is something on screen and
 * it is being replaced". Conflating them is what makes a polling page flicker: every refresh would
 * swap the table for a spinner.</p>
 */
export interface AsyncState<T> {
  data: T | null
  error: Error | null
  loading: boolean
  refreshing: boolean
  updatedAt: number | null
}

export interface AsyncResult<T> extends AsyncState<T> {
  reload: (options?: { quiet?: boolean }) => Promise<void>
  /** Replaces the data locally, for an optimistic update that the next refresh confirms. */
  mutate: (update: (current: T | null) => T | null) => void
}
/**
 * One load, cancellable, with the previous request aborted when the key changes.
 *
 * <p>`key` is the dependency list. Its length must be stable across renders — React compares
 * positions, not values. `load` is read through a ref, so it does not have to be memoised; callers
 * that need a fresh closure per key just close over the key.</p>
 */
export function useAsync<T>(
  load: (signal: AbortSignal) => Promise<T>,
  key: readonly unknown[],
): AsyncResult<T> {
  const loadRef = useRef(load)
  loadRef.current = load

  const [state, setState] = useState<AsyncState<T>>({
    data: null,
    error: null,
    loading: true,
    refreshing: false,
    updatedAt: null,
  })

  const generation = useRef(0)
  const controller = useRef<AbortController | null>(null)
  const mounted = useRef(true)
  const signature = JSON.stringify(key)
  const previousSignature = useRef<string | null>(null)

  useEffect(() => {
    mounted.current = true
    return () => {
      mounted.current = false
      controller.current?.abort()
    }
  }, [])

  const run = useCallback(async (options: { quiet?: boolean } = {}) => {
    const quiet = options.quiet === true
    controller.current?.abort()
    const next = new AbortController()
    controller.current = next
    const mine = ++generation.current

    setState((previous) => ({
      ...previous,
      loading: !quiet && previous.data === null,
      refreshing: quiet || previous.data !== null,
      error: quiet ? previous.error : null,
    }))

    try {
      const data = await loadRef.current(next.signal)
      if (!mounted.current || mine !== generation.current) return
      setState({ data, error: null, loading: false, refreshing: false, updatedAt: Date.now() })
    } catch (error) {
      if (next.signal.aborted || !mounted.current || mine !== generation.current) return
      setState((previous) => ({
        ...previous,
        error: error as Error,
        loading: false,
        refreshing: false,
      }))
    }
  }, [])

  useEffect(() => {
    if (previousSignature.current !== signature) {
      // A different question. Whatever is on screen answers the old one, so it is dropped rather
      // than shown for a moment under the new heading.
      previousSignature.current = signature
      setState({ data: null, error: null, loading: true, refreshing: false, updatedAt: null })
    }
    void run({ quiet: false })
    // The signature covers the caller's key; `load` is read through a ref on purpose.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [signature])

  const mutate = useCallback((update: (current: T | null) => T | null) => {
    setState((previous) => ({ ...previous, data: update(previous.data) }))
  }, [])

  return { ...state, reload: run, mutate }
}

/**
 * Repeats a task while something is still changing.
 *
 * <p>Three behaviours matter more than the interval: a hidden tab stops asking, a failing request
 * backs off instead of hammering, and the loop gives up after a bounded time so a page left open
 * overnight is not still polling. When it gives up, the screen offers a manual refresh rather than
 * pretending the data is live.</p>
 */
export function usePolling(
  task: (signal: AbortSignal) => Promise<void>,
  active: boolean,
  options: { intervalMs?: number; maxMs?: number; maxDelayMs?: number } = {},
): { exhausted: boolean } {
  const { intervalMs = 3000, maxMs = 180_000, maxDelayMs = 30_000 } = options
  const taskRef = useRef(task)
  taskRef.current = task
  const [exhausted, setExhausted] = useState(false)

  useEffect(() => {
    if (!active) {
      setExhausted(false)
      return
    }
    let cancelled = false
    let timer = 0
    let delay = intervalMs
    const startedAt = Date.now()
    const controller = new AbortController()

    const schedule = () => {
      timer = window.setTimeout(tick, delay)
    }

    const tick = async () => {
      if (cancelled) return
      if (document.hidden) {
        // A background tab does not need fresh numbers; waking it up every 3s is how a workbench
        // becomes the reason a laptop never sleeps.
        schedule()
        return
      }
      if (Date.now() - startedAt > maxMs) {
        setExhausted(true)
        return
      }
      try {
        await taskRef.current(controller.signal)
        delay = intervalMs
      } catch {
        delay = Math.min(delay * 2, maxDelayMs)
      }
      if (!cancelled) schedule()
    }

    schedule()
    return () => {
      cancelled = true
      window.clearTimeout(timer)
      controller.abort()
    }
  }, [active, intervalMs, maxMs, maxDelayMs])

  return { exhausted }
}

/** Copies text and reports success for long enough to show "Copied". */
export function useCopy(): { copied: string | null; copy: (text: string, id?: string) => void } {
  const [copied, setCopied] = useState<string | null>(null)
  const timer = useRef(0)

  useEffect(() => () => window.clearTimeout(timer.current), [])

  const copy = useCallback((text: string, id = 'default') => {
    const done = () => {
      setCopied(id)
      window.clearTimeout(timer.current)
      timer.current = window.setTimeout(() => setCopied(null), 1800)
    }
    if (navigator.clipboard?.writeText) {
      navigator.clipboard.writeText(text).then(done, () => fallbackCopy(text) && done())
    } else if (fallbackCopy(text)) {
      done()
    }
  }, [])

  return { copied, copy }
}

/** `navigator.clipboard` needs a secure context; a loopback origin is not always treated as one. */
function fallbackCopy(text: string): boolean {
  const area = document.createElement('textarea')
  area.value = text
  area.setAttribute('readonly', '')
  area.style.position = 'fixed'
  area.style.top = '-1000px'
  document.body.appendChild(area)
  area.select()
  let ok = false
  try {
    ok = document.execCommand('copy')
  } catch {
    ok = false
  }
  document.body.removeChild(area)
  return ok
}

export function useDocumentTitle(title: string): void {
  useEffect(() => {
    document.title = title ? `${title} · EventFlow` : 'EventFlow workbench'
  }, [title])
}

/** Closes a dialog on Escape and keeps Tab inside it. Returns the ref to attach to the dialog. */
export function useDialogFocus(onClose: () => void) {
  const ref = useRef<HTMLDivElement | null>(null)
  const restoreTo = useRef<Element | null>(null)
  // The caller passes a fresh arrow every render; keeping it in a ref means the effect runs once,
  // so typing inside the dialog does not re-run it and pull focus back to the first field.
  const close = useRef(onClose)
  close.current = onClose

  useEffect(() => {
    restoreTo.current = document.activeElement
    const node = ref.current
    const focusable = () =>
      Array.from(
        node?.querySelectorAll<HTMLElement>(
          'a[href], button:not([disabled]), textarea, input, select, [tabindex]:not([tabindex="-1"])',
        ) ?? [],
      ).filter((element) => element.offsetParent !== null)
    focusable()[0]?.focus()

    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.stopPropagation()
        close.current()
        return
      }
      if (event.key !== 'Tab') return
      const items = focusable()
      if (items.length === 0) return
      const first = items[0]
      const last = items[items.length - 1]
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault()
        last.focus()
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault()
        first.focus()
      }
    }

    document.addEventListener('keydown', onKeyDown)
    return () => {
      document.removeEventListener('keydown', onKeyDown)
      const previous = restoreTo.current
      if (previous instanceof HTMLElement && document.contains(previous)) previous.focus()
    }
  }, [])

  return ref
}
