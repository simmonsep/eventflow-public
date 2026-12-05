export interface User {
  username: string
  role: 'ADMIN' | 'VIEWER'
  workspaceSlug: string
}

export interface LoginResponse {
  token: string
  expiresInSeconds: number
  user: User
}

export interface Stats {
  accepted24h: number
  noRoute24h: number
  pendingDeliveries: number
  failedDeliveries: number
  succeeded24h: number
  failed24h: number
  successRate24h: number | null
  oldestPendingSeconds: number
  outboxPending: number
  rules: number
  targets: number
  sources: number
}

export interface Failure {
  deliveryId: string
  eventId: string
  eventType: string
  targetKey: string
  attempts: number
  lastStatusCode: number | null
  lastError: string | null
  updatedAt: string
}

export interface Overview {
  workspace: string
  role: string
  subject: string
  stats: Stats
  recentFailures: Failure[]
}

export interface EventRow {
  id: string
  eventType: string
  status: string
  receivedAt: string
  occurredAt: string | null
  correlationId: string | null
  payloadBytes: number
  sourceKey: string
  sourceName: string
  matchedRules: number
  deliveries: number
  succeeded: number
  failed: number
  pending: number
}

export interface EventPage {
  events: EventRow[]
  nextBefore: string | null
}

export interface EventDetail {
  id: string
  eventType: string
  eventVersion: string
  status: string
  receivedAt: string
  occurredAt: string | null
  correlationId: string | null
  payloadBytes: number
  payloadDigest: string
  sourceKey: string
  sourceName: string
  adapter: string
}

export interface RoutingRun {
  rulesEvaluated: number
  matchedCount: number
  routedAt: string
}

export interface Decision {
  id: string
  ruleId: string
  ruleName: string
  ruleVersion: number
  targetKey: string
  targetUrl: string
  reason: string
  decidedAt: string
  deliveryId: string | null
  deliveryStatus: string | null
}

export interface Delivery {
  id: string
  eventId: string
  targetId: string
  targetKey: string
  status: 'PENDING' | 'DELIVERING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED'
  attempts: number
  attemptRound: number
  nextAttemptAt: string | null
  lastStatusCode: number | null
  lastError: string | null
  replayBatchId: string | null
  createdAt: string
  completedAt: string | null
}

export interface Attempt {
  /** The row id, which is also what a diagnosis cites as ATTEMPT:&lt;id&gt;. */
  id: string
  round: number
  attemptNo: number
  startedAt: string
  finishedAt: string | null
  outcome: string
  statusCode: number | null
  errorClass: string | null
  errorDetail: string | null
  durationMs: number | null
}

export interface ReplayBatch {
  batchId: string
  eventCount: number
  deliveryCount: number
  createdAt: string
  reused: boolean
}

/**
 * The shape of a body, never its values. `fields` is one entry per leaf: a dotted path, a type, and
 * for strings the length. See `PayloadShape` on the server for why there is no masked preview.
 */
export interface PayloadSummary {
  redacted: true
  bytes: number
  digest: string
  json: boolean
  fields: { path: string; type: string }[]
  truncated: boolean
  note: string
}

export interface EventDetailResponse {
  event: EventDetail
  payloadSummary: PayloadSummary
  routingRun: RoutingRun | null
  decisions: Decision[]
  deliveries: Delivery[]
  replays: ReplayBatch[]
  attempts: Record<string, Attempt[]>
}

export interface Source {
  id: string
  sourceKey: string
  name: string
  adapter: string
  enabled: boolean
  timestampToleranceSeconds: number
  dedupWindowHours: number
  maxPayloadBytes: number
  secretConfigured: boolean
  ingestPath: string
}

/** The create response carries the signing secret; it is never returned again. */
export interface CreatedSource {
  source: Source
  secret: string
}

export interface Target {
  id: string
  targetKey: string
  name: string
  kind: string
  url: string
  enabled: boolean
  maxConcurrency: number
  timeoutMs: number
  maxAttempts: number
  /** Null on every read: the value never leaves the server. Only the create response carries it. */
  secret: string | null
  /** The header *name* is safe to show, and an operator needs to know a target authenticates. */
  authHeaderName: string | null
  bodyMode: 'ENVELOPE' | 'PAYLOAD'
}

/** The create response is the one place a target's signing secret appears. */
export interface CreatedTarget extends Target {
  secret: string
}

export interface Rule {
  id: string
  name: string
  priority: number
  enabled: boolean
  matchSourceId: string | null
  matchEventType: string | null
  /** Serialised JSON object of dotted-path to expected value; `null` or `{}` means "any payload". */
  matchPayload: string | null
  targetKey: string | null
  version: number
}

/** One row of a rule preview: what the saved rule would do to the event described in the request. */
export interface RulePreviewRow {
  ruleId: string
  rule: string
  version: number
  targetKey: string
  matched: boolean
  reason: string
}

export interface RulePreview {
  rulesEvaluated: number
  rulesMatched: number
  targets: string[]
  rows: RulePreviewRow[]
}

export interface ReplayImpact {
  targetId: string
  targetKey: string
  currentUrl: string
  snapshotUrl: string
  urlChanged: boolean
  enabled: boolean
  rules: number
}

export interface ReplayPreview {
  eventId: string
  targets: number
  impacts: ReplayImpact[]
}

export interface RetryResult {
  deliveryId: string
  round: number
  deliveryIdUnchanged: boolean
}

/** One citation behind a sentence. `ref` is a row id, or a metric key for METRIC. */
export interface DiagnosisEvidence {
  kind: 'EVENT' | 'ROUTING_RUN' | 'DECISION' | 'DELIVERY' | 'ATTEMPT' | 'METRIC'
  ref: string
  label: string | null
}

/**
 * FACT is what the server proved, INFERENCE is the model's reading of it, RECOMMENDATION is advice.
 * The UI renders them differently on purpose: a reader must be able to tell which sentence they can
 * check against a row.
 */
export interface DiagnosisFinding {
  id: string
  ordinal: number
  kind: 'FACT' | 'INFERENCE' | 'RECOMMENDATION'
  text: string
  evidence: DiagnosisEvidence[]
}

export interface DiagnosisToolCall {
  ordinal: number
  tool: string
  status: 'OK' | 'ERROR' | 'DENIED' | 'BUDGET'
  rows: number | null
  durationMs: number | null
  errorClass: string | null
}

export interface DiagnosisRun {
  id: string
  workspaceId: string
  eventId: string
  status: 'QUEUED' | 'RUNNING' | 'SUCCEEDED' | 'DEGRADED' | 'FAILED'
  requestedBy: string
  modelId: string
  promptVersion: string
  toolCalls: number
  tokensIn: number
  tokensOut: number
  costMicros: number
  errorClass: string | null
  errorDetail: string | null
  attempts: number
  requestedAt: string
  startedAt: string | null
  finishedAt: string | null
}

/** The numbers the report is allowed to quote; computed by the server, never by the model. */
export interface DiagnosisFacts {
  eventId: string
  eventType: string
  eventStatus: string
  receivedAt: string
  sourceKey: string
  payloadBytes: number
  payloadDigest: string
  routing: { rulesEvaluated: number; matched: number; routedAt: string } | null
  decisions: { id: string; targetKey: string; ruleVersion: number }[]
  deliveries: {
    id: string
    targetKey: string
    state: string
    attempts: number
    round: number
    lastStatusCode: number | null
    lastError: string | null
    attemptLog: {
      id: string
      round: number
      attemptNo: number
      outcome: string
      statusCode: number | null
      errorClass: string | null
      durationMs: number | null
    }[]
  }[]
  aggregate: {
    deliveries: number
    succeeded: number
    failed: number
    pending: number
    successRate: number | null
    attempts: number
    failureClasses: Record<string, number>
    latencyP50Ms: number | null
    latencyMaxMs: number | null
    routed: boolean
  }
}

export interface DiagnosisView {
  run: DiagnosisRun
  facts: DiagnosisFacts
  findings: DiagnosisFinding[]
  toolCalls: DiagnosisToolCall[]
}
