import { useCallback, useState } from 'react'
import { api } from '../api'
import type { DiagnosisEvidence, DiagnosisRun, DiagnosisView } from '../types'
import { formatTime } from '../format'
import { useAsync, usePolling } from '../hooks'
import { Card, Empty, ErrorNote, Loading, Notice } from '../ui'

/**
 * The diagnosis for one event.
 *
 * <p>Three things it refuses to do: show a sentence without its citation, show a number the model
 * produced, or call a degraded run a normal one. The facts block is always rendered from the
 * server's own numbers, so a report whose prose is missing still tells the operator what happened —
 * and a report whose prose is present can be checked against the same block.</p>
 *
 * <p>Citations are buttons. A reader who cannot follow a sentence to the row behind it has been
 * asked to trust it, which is the opposite of what this panel is for.</p>
 */
export default function DiagnosisPanel({
  eventId,
  canOperate,
  onFocusEvidence,
}: {
  eventId: string
  canOperate: boolean
  onFocusEvidence: (evidence: DiagnosisEvidence) => void
}) {
  const load = useCallback(
    async (signal: AbortSignal) => {
      const runs = await api.diagnoses(eventId, signal)
      const latest = runs[0] ?? null
      if (!latest) return { run: null as DiagnosisRun | null, view: null as DiagnosisView | null }
      return { run: latest, view: await api.diagnosis(latest.id, signal) }
    },
    [eventId],
  )

  const { data, error, loading, reload, mutate } = useAsync(load, [eventId])
  const [busy, setBusy] = useState(false)
  const [actionError, setActionError] = useState<Error | null>(null)

  const run = data?.run ?? null
  const view = data?.view ?? null
  const inFlight = run?.status === 'QUEUED' || run?.status === 'RUNNING'

  // Only while the run can still change. A finished report is never refetched.
  usePolling(
    async (signal) => {
      if (!run) return
      const next = await api.diagnosis(run.id, signal)
      mutate(() => ({ run: next.run, view: next }))
    },
    Boolean(inFlight),
    { intervalMs: 1400, maxMs: 180_000 },
  )

  async function diagnose() {
    setBusy(true)
    setActionError(null)
    try {
      const queued = await api.requestDiagnosis(eventId)
      mutate(() => ({ run: queued, view: null }))
    } catch (failure) {
      setActionError(failure as Error)
    } finally {
      setBusy(false)
    }
  }

  return (
    <Card
      title="Diagnosis"
      description="An asynchronous, read-only report over the rows above. It cites what it used; it cannot change anything."
      actions={
        <button
          type="button"
          className="primary"
          onClick={diagnose}
          disabled={!canOperate || busy || Boolean(inFlight)}
          title={
            !canOperate
              ? 'Your role can read a diagnosis but not request one'
              : inFlight
                ? 'A run is already in progress'
                : 'Ask the model to explain this event from the stored facts'
          }
        >
          {inFlight ? 'Analysing…' : run ? 'Analyse again' : 'Diagnose'}
        </button>
      }
    >
      {actionError && <ErrorNote error={actionError} />}
      {error && <ErrorNote error={error} onRetry={() => reload()} compact />}

      {loading && !data && <Loading label="Looking for an earlier diagnosis" rows={2} />}

      {!loading && !run && (
        <Empty
          title="No diagnosis yet"
          hint="The report is generated in the background and cites the stored rows. Until one exists, the timeline above is the complete record."
        />
      )}

      {run && (
        <>
          <div className="diagnosis-head">
            <span className={`badge ${runTone(run.status)}`}>{statusText(run.status)}</span>
            <span className="muted small">
              {run.modelId} · {run.promptVersion} · {run.toolCalls} tool call
              {run.toolCalls === 1 ? '' : 's'}
              {run.tokensIn + run.tokensOut > 0 && ` · ${run.tokensIn + run.tokensOut} tokens`}
              {run.finishedAt ? ` · ${formatTime(run.finishedAt)}` : ''}
              {run.requestedBy ? ` · asked by ${run.requestedBy}` : ''}
            </span>
          </div>

          {run.status === 'QUEUED' && (
            <Notice tone="info" title="Queued">
              <span>The request was accepted. The worker picks it up next; this panel updates itself.</span>
            </Notice>
          )}

          {run.status === 'RUNNING' && (
            <Notice tone="info" title="Running">
              <span>The model is reading the rows. This usually takes a few seconds.</span>
            </Notice>
          )}

          {run.status === 'DEGRADED' && (
            <Notice tone="warn" title="Degraded">
              <span>
                The report is incomplete: a tool or the model did not finish. The facts below are the
                server's and are still complete for what they cover.
              </span>
            </Notice>
          )}

          {run.status === 'FAILED' && (
            <Notice tone="bad" title="This run failed">
              <span>
                {run.errorClass ?? 'The run ended without a report'}
                {run.errorDetail ? ` — ${run.errorDetail}` : ''}. The timeline and the retry controls above
                do not depend on it.
              </span>
            </Notice>
          )}

          {view && <Facts facts={view.facts} />}

          {view && view.findings.length > 0 && (
            <ol className="findings">
              {view.findings.map((finding) => (
                <li key={finding.id} className={`finding ${finding.kind.toLowerCase()}`}>
                  <span className="kind">{finding.kind.toLowerCase()}</span>
                  <p>{finding.text}</p>
                  <div className="evidence">
                    {finding.evidence.map((cite) => (
                      <button
                        key={`${cite.kind}:${cite.ref}`}
                        type="button"
                        className="chip"
                        onClick={() => onFocusEvidence(cite)}
                        title={`${cite.kind} ${cite.ref} — open the row this sentence used`}
                      >
                        {cite.label ?? cite.kind.toLowerCase()} · <code>{short(cite.ref)}</code>
                      </button>
                    ))}
                  </div>
                </li>
              ))}
            </ol>
          )}

          {view && view.findings.length === 0 && run.status !== 'QUEUED' && run.status !== 'RUNNING' && (
            <p className="muted small">
              This run produced no findings. The facts above are still the server's own numbers, and the
              timeline is unchanged.
            </p>
          )}

          {view && view.toolCalls.length > 0 && (
            <details className="tool-calls">
              <summary>Tool calls ({view.toolCalls.length})</summary>
              <ul>
                {view.toolCalls.map((call) => (
                  <li key={call.ordinal}>
                    <code>{call.tool}</code> — {call.status.toLowerCase()}
                    {call.rows !== null && ` · ${call.rows} row(s)`}
                    {call.durationMs !== null && ` · ${call.durationMs} ms`}
                    {call.errorClass && ` · ${call.errorClass}`}
                  </li>
                ))}
              </ul>
            </details>
          )}
        </>
      )}
    </Card>
  )
}

function Facts({ facts }: { facts: DiagnosisView['facts'] }) {
  const aggregate = facts.aggregate
  const rate = aggregate.successRate === null ? '—' : `${Math.round(aggregate.successRate * 100)}%`
  const failures = Object.entries(aggregate.failureClasses)
  return (
    <div className="facts" id="diagnosis-facts">
      <div>
        <span>Deliveries</span>
        <strong>
          {aggregate.succeeded} ok / {aggregate.failed} failed
          {aggregate.pending > 0 ? ` / ${aggregate.pending} pending` : ''}
        </strong>
      </div>
      <div>
        <span>Success rate</span>
        <strong>{rate}</strong>
      </div>
      <div>
        <span>Attempts</span>
        <strong>{aggregate.attempts}</strong>
      </div>
      <div>
        <span>Latency p50 / max</span>
        <strong>
          {aggregate.latencyP50Ms ?? '—'} / {aggregate.latencyMaxMs ?? '—'} ms
        </strong>
      </div>
      <div>
        <span>Failure classes</span>
        <strong>{failures.length === 0 ? 'none' : failures.map(([name, count]) => `${name} ×${count}`).join(', ')}</strong>
      </div>
      <div>
        <span>Routed</span>
        <strong>{aggregate.routed ? 'yes' : 'no — never routed'}</strong>
      </div>
    </div>
  )
}

function runTone(status: string): string {
  if (status === 'SUCCEEDED') return 'ok'
  if (status === 'FAILED') return 'bad'
  if (status === 'DEGRADED') return 'warn'
  return 'idle'
}

function statusText(status: string): string {
  if (status === 'QUEUED') return 'queued'
  if (status === 'RUNNING') return 'running'
  if (status === 'SUCCEEDED') return 'completed'
  if (status === 'DEGRADED') return 'degraded'
  if (status === 'FAILED') return 'failed'
  return status.toLowerCase()
}

function short(id: string): string {
  return id.length <= 8 ? id : id.slice(0, 8)
}
