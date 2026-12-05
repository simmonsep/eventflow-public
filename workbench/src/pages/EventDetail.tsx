import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import { ApiError, api } from '../api'
import type { Delivery, DiagnosisEvidence, EventDetailResponse, ReplayBatch, ReplayPreview } from '../types'
import { formatBytes, formatRelative, formatTime } from '../format'
import { useAsync, useDocumentTitle, usePolling } from '../hooks'
import { absoluteUrl, href, navigate, type Route } from '../router'
import { Card, CopyButton, Dialog, Empty, ErrorNote, Field, Loading, Notice, PageHeader, StatusBadge } from '../ui'
import DiagnosisPanel from './DiagnosisPanel'

/**
 * One event, read in the order it happened: ingress, routing, then each target separately.
 *
 * <p>The three stages are not decoration. "Accepted but not routed", "routed but nothing matched"
 * and "routed, and this target failed" are different problems with different owners, and a page
 * that merges them into one status badge makes the operator guess which one they are looking at.</p>
 */
export default function EventDetailPage({
  eventId,
  route,
  canOperate,
}: {
  eventId: string
  route: Route
  canOperate: boolean
}) {
  const load = useCallback((signal: AbortSignal) => api.event(eventId, signal), [eventId])
  const { data, error, loading, refreshing, reload, mutate } = useAsync(load, [eventId])
  useDocumentTitle(data ? data.event.eventType : 'Event')

  const [actionError, setActionError] = useState<Error | null>(null)
  const [notice, setNotice] = useState<{ tone: 'info' | 'ok' | 'warn' | 'bad'; title: string; body?: string } | null>(null)

  const [retryTarget, setRetryTarget] = useState<Delivery | null>(null)
  const [retryReason, setRetryReason] = useState('')
  const [busy, setBusy] = useState(false)

  const [replayOpen, setReplayOpen] = useState(false)
  const [preview, setPreview] = useState<ReplayPreview | null>(null)
  const [previewError, setPreviewError] = useState<Error | null>(null)
  const [replayReason, setReplayReason] = useState('')
  const [replayResult, setReplayResult] = useState<ReplayBatch | null>(null)
  const [replayKey, setReplayKey] = useState('')

  // A retry is acknowledged long before it is decided. The id is kept here so the page can follow
  // the round it just opened instead of telling the operator "queued" and walking away.
  const [watching, setWatching] = useState<{ deliveryId: string; round: number; until: number } | null>(null)

  const focus = route.query.get('focus')
  const pending = useMemo(
    () => data?.deliveries.some((delivery) => delivery.status === 'PENDING' || delivery.status === 'DELIVERING') ?? false,
    [data],
  )

  // Live while something can still change: a delivery in flight, or a retry the page is following.
  usePolling(
    async (signal) => {
      const next = await api.event(eventId, signal)
      mutate(() => next)
      if (!watching) return
      const delivery = next.deliveries.find((item) => item.id === watching.deliveryId)
      if (delivery?.status === 'SUCCEEDED') {
        setNotice({
          tone: 'ok',
          title: `Delivered on round ${watching.round}`,
          body: 'The delivery id did not change, so a receiver that deduplicates on it saw one side effect.',
        })
        setWatching(null)
        return
      }
      if (delivery?.status === 'FAILED' && delivery.attemptRound === watching.round) {
        setNotice({
          tone: 'bad',
          title: `Round ${watching.round} failed again`,
          body: delivery.lastError ?? 'The receiver refused the retry.',
        })
        setWatching(null)
        return
      }
      if (Date.now() > watching.until) {
        setNotice({
          tone: 'warn',
          title: `Round ${watching.round} has not finished yet`,
          body: 'The page stopped following it. Refresh to see the result.',
        })
        setWatching(null)
      }
    },
    pending || watching !== null,
    { intervalMs: 2500, maxMs: 180_000 },
  )

  // A citation or a copied link points at a row. Jump to it once, and mark it while it is read.
  // Polling replaces `data` every few seconds, so the jump is keyed on the target, not the data.
  const focusKey = focus ?? ''
  const handledFocus = useRef<string | null>(null)
  useEffect(() => {
    if (!focusKey || !data) return
    if (handledFocus.current === focusKey) return
    const target = document.getElementById(focusKey)
    if (!target) return
    handledFocus.current = focusKey
    target.scrollIntoView({ block: 'center', behavior: 'smooth' })
    target.classList.add('focused')
    const timer = window.setTimeout(() => target.classList.remove('focused'), 2600)
    return () => {
      window.clearTimeout(timer)
      target.classList.remove('focused')
    }
  }, [focusKey, data])

  async function submitRetry() {
    if (!retryTarget) return
    setBusy(true)
    setActionError(null)
    try {
      const result = await api.retryDelivery(retryTarget.id, retryReason)
      setNotice({
        tone: 'info',
        title: `Requeued as round ${result.round}`,
        body: 'The delivery id is unchanged. The result appears here as soon as the worker reports it.',
      })
      setRetryTarget(null)
      setRetryReason('')
      setWatching({ deliveryId: result.deliveryId, round: result.round, until: Date.now() + 60_000 })
      await reload({ quiet: true })
    } catch (failure) {
      setActionError(failure as Error)
    } finally {
      setBusy(false)
    }
  }

  async function openReplay() {
    setReplayOpen(true)
    setPreview(null)
    setPreviewError(null)
    setReplayResult(null)
    setActionError(null)
    // One key per confirmation intent. Re-opening the dialog is a new intent; a failed attempt is
    // not, and keeps its key so the server can recognise the retry.
    setReplayKey(newKey())
    try {
      setPreview(await api.replayPreview(eventId))
    } catch (failure) {
      setPreviewError(failure as Error)
    }
  }

  async function confirmReplay() {
    setBusy(true)
    setActionError(null)
    try {
      const result = await api.replay(eventId, replayReason, replayKey)
      setReplayResult(result)
      setNotice({
        tone: 'ok',
        title: result.reused ? 'That confirmation was already applied' : `Replay created ${result.deliveryCount} deliveries`,
        body: result.reused
          ? 'The server returned the batch it had already created for this key. Nothing was sent twice.'
          : 'The event id stayed the same; the new deliveries are listed under the original ones.',
      })
      await reload({ quiet: true })
    } catch (failure) {
      const failure_ = failure as ApiError
      if (failure_ instanceof ApiError && failure_.unknown) {
        // No answer came back. The write may have landed, so the key is kept and the next press is
        // the same intent, which is exactly what the idempotency key is for.
        setNotice({
          tone: 'warn',
          title: 'The replay may or may not have been created',
          body: 'Press Confirm again: it reuses the same idempotency key, so a second batch cannot be created by accident.',
        })
      } else {
        setActionError(failure as Error)
      }
    } finally {
      setBusy(false)
    }
  }

  const focusEvidence = useCallback(
    (evidence: DiagnosisEvidence) => {
      const target = evidenceId(evidence)
      if (!target || !document.getElementById(target)) {
        setNotice({
          tone: 'warn',
          title: 'That citation is not on this page',
          body: `${evidence.kind.toLowerCase()} ${evidence.ref} was not found among this event's rows. It is shown so the citation stays checkable, not to send you somewhere unrelated.`,
        })
        return
      }
      navigate(href(`/events/${eventId}`, { focus: target }), { replace: true })
    },
    [eventId],
  )

  if (loading && !data) return <Loading label="Loading the event" rows={5} />
  if (error && !data) return <ErrorNote error={error} onRetry={() => reload()} />
  if (!data) return null

  const { event, routingRun, decisions, deliveries, replays } = data
  const failed = deliveries.filter((delivery) => delivery.status === 'FAILED' || delivery.status === 'CANCELLED')
  const replayTargets = new Set(deliveries.filter((delivery) => delivery.replayBatchId).map((delivery) => delivery.id))

  return (
    <div className="stack">
      <PageHeader
        back={{ href: '#/events', label: 'Events' }}
        title={<code>{event.eventType}</code>}
        lead={
          <>
            received {formatTime(event.receivedAt)} · {event.sourceKey} ({event.adapter}) ·{' '}
            <span className="mono-id">{event.id}</span>
          </>
        }
        actions={
          <>
            <button type="button" className="ghost" onClick={() => reload()} disabled={refreshing}>
              {refreshing ? 'Refreshing…' : 'Refresh'}
            </button>
            <CopyButton value={absoluteUrl(href(`/events/${eventId}`))} label="Copy link" id="event" />
            <button
              type="button"
              className="primary"
              onClick={openReplay}
              disabled={!canOperate || decisions.length === 0}
              title={
                !canOperate
                  ? 'Your role can read but not replay'
                  : decisions.length === 0
                    ? 'This event was never routed, so there is nothing to replay'
                    : 'Create new deliveries for the targets this event originally matched'
              }
            >
              Replay…
            </button>
          </>
        }
      />

      {error && <ErrorNote error={error} onRetry={() => reload()} compact />}
      {actionError && <ErrorNote error={actionError} />}
      {notice && (
        <Notice tone={notice.tone} title={notice.title} action={<button type="button" className="subtle small" onClick={() => setNotice(null)}>Dismiss</button>}>
          {notice.body && <span>{notice.body}</span>}
        </Notice>
      )}

      <div className="summary-grid" id="event">
        <div className="summary-item">
          <span>Status</span>
          <StatusBadge status={event.status} />
        </div>
        <div className="summary-item">
          <span>Rules matched</span>
          <strong>{routingRun ? routingRun.matchedCount : 'not routed yet'}</strong>
        </div>
        <div className="summary-item">
          <span>Deliveries</span>
          <strong>
            {deliveries.length}
            {failed.length > 0 && <span className="badge bad gap-left">{failed.length} failed</span>}
          </strong>
        </div>
        <div className="summary-item">
          <span>Payload</span>
          <strong>{formatBytes(event.payloadBytes)}</strong>
        </div>
        <div className="summary-item">
          <span>Correlation</span>
          <code>{event.correlationId ?? '—'}</code>
        </div>
        <div className="summary-item">
          <span>Replays</span>
          <strong>{replays.length}</strong>
        </div>
      </div>

      <Card
        title={
          <span className="stage-head">
            <span className="stage-index">1</span> Ingress
          </span>
        }
        description="What arrived, from where, and the digest of the exact bytes that were signed."
      >
        <dl className="definitions two-col">
          <div>
            <dt>Source</dt>
            <dd>
              <code>{event.sourceKey}</code>
              <span className="cell-sub">{event.sourceName}</span>
            </dd>
          </div>
          <div>
            <dt>Adapter</dt>
            <dd>{event.adapter}</dd>
          </div>
          <div>
            <dt>Received</dt>
            <dd title={event.receivedAt}>
              {formatTime(event.receivedAt)} <span className="muted small">({formatRelative(event.receivedAt)})</span>
            </dd>
          </div>
          <div>
            <dt>Occurred</dt>
            <dd>{event.occurredAt ? formatTime(event.occurredAt) : <span className="muted">not supplied</span>}</dd>
          </div>
          <div>
            <dt>Payload digest</dt>
            <dd>
              <code title={event.payloadDigest}>{event.payloadDigest.slice(0, 24)}…</code>
            </dd>
          </div>
          <div>
            <dt>Event id</dt>
            <dd>
              <code>{event.id}</code> <CopyButton value={event.id} label="Copy" id="event-id" />
            </dd>
          </div>
        </dl>
      </Card>

      <Card
        id="routing"
        title={
          <span className="stage-head">
            <span className="stage-index">2</span> Routing
          </span>
        }
        description="Every enabled rule was evaluated once, in priority order. A decision keeps the rule version it used."
        actions={
          routingRun && (
            <span className="muted small">
              {routingRun.rulesEvaluated} evaluated · {routingRun.matchedCount} matched · {formatTime(routingRun.routedAt)}
            </span>
          )
        }
      >
        {!routingRun ? (
          <Empty
            title="Accepted, not routed yet"
            hint="The event is stored and safe; the routing consumer has not processed it. If this does not change, the consumer or its Kafka lag is the thing to look at — not this event."
          />
        ) : decisions.length === 0 ? (
          <div className="stack tight">
            <Notice tone="warn" title="Routed, and no rule matched">
              <span>
                {routingRun.rulesEvaluated === 0
                  ? 'No enabled rule existed in this workspace when this event was routed, so there was nothing to evaluate.'
                  : `All ${routingRun.rulesEvaluated} enabled rules said no.`}{' '}
                Nothing was decided, so there is nothing to replay: a replay re-sends the decisions
                recorded at the time, it does not re-run today's rules.
              </span>
            </Notice>
            <p className="muted small">
              To deliver this event under a rule you add now, the sender has to <strong>send it again as a
              new event</strong> — a new <code>X-EventFlow-Idempotency-Key</code> and a fresh signature.
              Reusing the old key is answered with the original event and delivers nothing, which is the
              duplicate rule doing its job. The new rule applies to events accepted after it is enabled.
            </p>
            <a className="inline-link" href="#/config/rules">
              Open the rules →
            </a>
          </div>
        ) : (
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Rule</th>
                  <th>Target</th>
                  <th>URL used</th>
                  <th>Why</th>
                  <th>Delivery</th>
                </tr>
              </thead>
              <tbody>
                {decisions.map((decision) => (
                  <tr key={decision.id} id={`decision-${decision.id}`}>
                    <td>
                      {decision.ruleName}
                      <span className="cell-sub">
                        {decision.ruleId.slice(0, 8)} · v{decision.ruleVersion}
                      </span>
                    </td>
                    <td>
                      <code>{decision.targetKey}</code>
                    </td>
                    <td className="break" title={decision.targetUrl}>
                      {decision.targetUrl}
                    </td>
                    <td className="muted small">{decision.reason}</td>
                    <td>
                      {decision.deliveryStatus ? (
                        <StatusBadge status={decision.deliveryStatus} compact />
                      ) : (
                        <span className="muted">—</span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      <Card
        title={
          <span className="stage-head">
            <span className="stage-index">3</span> Deliveries
          </span>
        }
        description="One row per target. A retry keeps the delivery id; a replay creates a new one next to it."
        actions={
          !canOperate ? <span className="muted small">Read-only: your role can inspect but not retry</span> : undefined
        }
      >
        {deliveries.length === 0 ? (
          <Empty
            title="No delivery was created"
            hint="Nothing was routed to a target, so there is nothing to deliver, retry or replay."
          />
        ) : (
          <div className="delivery-list">
            {deliveries.map((delivery) => (
              <DeliveryCard
                key={delivery.id}
                delivery={delivery}
                attempts={data.attempts[delivery.id] ?? []}
                canOperate={canOperate}
                isReplay={replayTargets.has(delivery.id)}
                onRetry={() => {
                  setRetryTarget(delivery)
                  setRetryReason('')
                  setActionError(null)
                }}
              />
            ))}
          </div>
        )}
      </Card>

      <DiagnosisPanel eventId={eventId} canOperate={canOperate} onFocusEvidence={focusEvidence} />

      <Card
        id="payload"
        title="Payload"
        description="What arrived, described by shape. The values are not part of this response — see the note below."
      >
        <div className="payload-shape">
          <div className="payload-facts">
            <span>
              <strong>{formatBytes(event.payloadBytes)}</strong> received
            </span>
            <span>
              SHA-256 <code title={event.payloadDigest}>{event.payloadDigest.slice(0, 24)}…</code>
            </span>
            <span>{data.payloadSummary.fields.length} field{data.payloadSummary.fields.length === 1 ? '' : 's'}</span>
          </div>
          {!data.payloadSummary.json ? (
            <Notice tone="warn" title="This row does not hold JSON">
              <span>
                The stored body could not be parsed as JSON. It was written outside the ingest path; the
                event page and the pipeline only ever store JSON bodies.
              </span>
            </Notice>
          ) : data.payloadSummary.fields.length === 0 ? (
            <Empty title="An empty body" hint="No fields were recorded. The digest above still describes the bytes." />
          ) : (
            <>
              <div className="table-wrap">
                <table className="table compact">
                  <thead>
                    <tr>
                      <th>Path</th>
                      <th>Type</th>
                    </tr>
                  </thead>
                  <tbody>
                    {data.payloadSummary.fields.map((field) => (
                      <tr key={field.path}>
                        <td>
                          <code>{field.path}</code>
                        </td>
                        <td className="muted">{field.type}</td>
                      </tr>
                    ))}
                  </tbody>
                </table>
              </div>
              {data.payloadSummary.truncated && (
                <p className="muted small">The body has more fields than this list shows; it stops at 40.</p>
              )}
            </>
          )}
        </div>
        <p className="payload-note">
          <strong>No values are returned.</strong> A webhook body is the sender's data: it is stored byte for
          byte and the delivery worker and the diagnosis need it, but a read view that returned it would put
          it in every browser, every cache and every screenshot. What is here — paths, types, string lengths,
          size and digest — is enough to see the shape and to compare the digest with the sender. To see the
          values for a specific event, read it where it is stored; there is no download in this interface,
          for any role.
        </p>
      </Card>

      <Card title="Replay batches" description="Each confirmed replay is one batch. It never modifies the deliveries above.">
        {replays.length === 0 ? (
          <Empty title="Never replayed" hint="A replay creates new deliveries and keeps this event's id." />
        ) : (
          <div className="table-wrap">
            <table className="table compact">
              <thead>
                <tr>
                  <th>Batch</th>
                  <th>Created</th>
                  <th className="num">Events</th>
                  <th className="num">Deliveries</th>
                </tr>
              </thead>
              <tbody>
                {replays.map((batch) => (
                  <tr key={batch.batchId}>
                    <td>
                      <code>{batch.batchId.slice(0, 8)}</code>
                    </td>
                    <td title={batch.createdAt}>{formatTime(batch.createdAt)}</td>
                    <td className="num">{batch.eventCount}</td>
                    <td className="num">{batch.deliveryCount}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      {retryTarget && (
        <Dialog
          title={`Retry the delivery to ${retryTarget.targetKey}`}
          description="The delivery id stays the same, so a receiver that deduplicates on it will not perform the side effect twice."
          onClose={() => setRetryTarget(null)}
          footer={
            <>
              <button type="button" className="ghost" onClick={() => setRetryTarget(null)}>
                Cancel
              </button>
              <button type="button" className="primary" onClick={submitRetry} disabled={busy}>
                {busy ? 'Retrying…' : 'Retry now'}
              </button>
            </>
          }
        >
          <dl className="definitions two-col">
            <div>
              <dt>Delivery</dt>
              <dd>
                <code>{retryTarget.id}</code>
              </dd>
            </div>
            <div>
              <dt>Round</dt>
              <dd>
                {retryTarget.attemptRound} → {retryTarget.attemptRound + 1}
              </dd>
            </div>
          </dl>
          {retryTarget.lastError && <p className="error-text small break">Last error: {retryTarget.lastError}</p>}
          <Field label="Reason (kept in the audit trail)">
            <input
              value={retryReason}
              onChange={(event) => setRetryReason(event.target.value)}
              placeholder="receiver recovered"
              autoFocus
            />
          </Field>
        </Dialog>
      )}

      {replayOpen && (
        <Dialog
          wide
          title="Replay this event"
          description="The targets come from the decisions recorded when this event was routed, not from the rules as they are now. Their addresses and enabled state are current. Replaying creates new deliveries; the ones already here are not touched."
          onClose={() => setReplayOpen(false)}
          footer={
            <>
              <button type="button" className="ghost" onClick={() => setReplayOpen(false)}>
                Close
              </button>
              <button
                type="button"
                className="primary"
                onClick={confirmReplay}
                disabled={busy || replayResult !== null || !preview || preview.targets === 0}
              >
                {busy
                  ? 'Replaying…'
                  : replayResult
                    ? 'Replay created'
                    : `Confirm replay${preview?.targets ? ` to ${preview.targets} target${preview.targets === 1 ? '' : 's'}` : ''}`}
              </button>
            </>
          }
        >
          {previewError ? (
            <ErrorNote error={previewError} onRetry={openReplay} />
          ) : !preview ? (
            <Loading label="Building the preview" rows={3} />
          ) : (
            <>
              {preview.targets === 0 ? (
                <Notice tone="warn" title="There is nothing to replay">
                  <span>
                    This event has no routing decision, so there is no target to replay to. Adding a rule
                    now does not change that — a replay re-sends what was decided at the time. To deliver
                    it under the new rule, the sender has to send it again as a new event with a new
                    idempotency key.
                  </span>
                </Notice>
              ) : (
                <div className="table-wrap">
                  <table className="table compact">
                    <thead>
                      <tr>
                        <th>Target</th>
                        <th>URL now</th>
                        <th className="num">Rules</th>
                        <th>State</th>
                      </tr>
                    </thead>
                    <tbody>
                      {preview.impacts.map((impact) => (
                        <tr key={impact.targetId}>
                          <td>
                            <code>{impact.targetKey}</code>
                          </td>
                          <td className="break" title={`snapshot: ${impact.snapshotUrl}`}>
                            {impact.currentUrl}
                            {impact.urlChanged && <span className="badge warn gap-left">moved</span>}
                          </td>
                          <td className="num">{impact.rules}</td>
                          <td>
                            {impact.enabled ? (
                              <span className="badge ok">enabled</span>
                            ) : (
                              <span className="badge bad">disabled — no call</span>
                            )}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}

              <Notice tone="info" title="A replay is a second side effect">
                <span>
                  Every target above that is enabled will be called again. Receivers that deduplicate on{' '}
                  <code>X-EventFlow-Delivery-Id</code> will see a new id, because these are new deliveries.
                </span>
              </Notice>

              {replayResult ? (
                <Notice tone="ok" title={`Batch ${replayResult.batchId.slice(0, 8)}`}>
                  <span>
                    {replayResult.deliveryCount} deliveries across {replayResult.eventCount} event
                    {replayResult.eventCount === 1 ? '' : 's'}
                    {replayResult.reused ? ' · the existing batch was returned for this key' : ''}. They appear
                    above, marked as replays.
                  </span>
                </Notice>
              ) : (
                <Field label="Reason" hint="Recorded with the batch, so a later reader knows why it happened.">
                  <input
                    value={replayReason}
                    onChange={(event) => setReplayReason(event.target.value)}
                    placeholder="receiver was down during the original attempt"
                  />
                </Field>
              )}
            </>
          )}
        </Dialog>
      )}
    </div>
  )
}

function DeliveryCard({
  delivery,
  attempts,
  canOperate,
  isReplay,
  onRetry,
}: {
  delivery: Delivery
  attempts: EventDetailResponse['attempts'][string]
  canOperate: boolean
  isReplay: boolean
  onRetry: () => void
}) {
  const failed = delivery.status === 'FAILED' || delivery.status === 'CANCELLED'
  const waiting = delivery.status === 'PENDING' || delivery.status === 'DELIVERING'
  const link = absoluteUrl(href(`/events/${delivery.eventId}`, { focus: `delivery-${delivery.id}` }))

  return (
    <article className={`delivery${failed ? ' failed' : waiting ? ' pending' : ''}`} id={`delivery-${delivery.id}`}>
      <header className="delivery-head">
        <div className="delivery-title">
          <strong>
            <code>{delivery.targetKey}</code>
          </strong>
          <StatusBadge status={delivery.status} />
          {isReplay && <span className="badge info">replay</span>}
          {delivery.attemptRound > 0 && <span className="badge idle">round {delivery.attemptRound}</span>}
        </div>
        <div className="delivery-actions">
          <div className="delivery-meta">
            <span>
              {delivery.attempts} attempt{delivery.attempts === 1 ? '' : 's'}
            </span>
            {delivery.nextAttemptAt && (
              <span title={formatTime(delivery.nextAttemptAt)}>
                next attempt {formatRelative(delivery.nextAttemptAt)}
              </span>
            )}
            {delivery.lastStatusCode !== null && <span>HTTP {delivery.lastStatusCode}</span>}
          </div>
          <CopyButton value={link} label="Copy link" id={`delivery-${delivery.id}`} />
          <button
            type="button"
            className="ghost small"
            onClick={onRetry}
            disabled={!canOperate || !failed}
            title={
              !canOperate
                ? 'Your role can read but not retry'
                : failed
                  ? 'Reopen this delivery for one more attempt, keeping its id'
                  : 'Only a failed or cancelled delivery can be retried'
            }
          >
            Retry
          </button>
        </div>
      </header>

      {delivery.lastError && <p className="error-text small break">{delivery.lastError}</p>}
      <p className="muted small">
        created {formatTime(delivery.createdAt)}
        {delivery.completedAt ? ` · settled ${formatTime(delivery.completedAt)}` : ''}
      </p>

      {attempts.length === 0 ? (
        <p className="muted small">No attempt recorded yet.</p>
      ) : (
        <details className="attempts" open={failed}>
          <summary>
            {attempts.length} attempt{attempts.length === 1 ? '' : 's'} recorded
          </summary>
          <div className="table-wrap">
            <table className="table compact">
              <thead>
                <tr>
                  <th>Round</th>
                  <th className="num">#</th>
                  <th>Outcome</th>
                  <th>Code</th>
                  <th>Detail</th>
                  <th>Duration</th>
                  <th>Started</th>
                </tr>
              </thead>
              <tbody>
                {attempts.map((attempt) => (
                  <tr key={attempt.id} id={`attempt-${attempt.id}`}>
                    <td>{attempt.round}</td>
                    <td className="num">{attempt.attemptNo}</td>
                    <td>
                      <span
                        className={`badge ${
                          attempt.outcome === 'SUCCESS' ? 'ok' : attempt.outcome === 'PERMANENT' ? 'bad' : 'warn'
                        }`}
                      >
                        {attempt.outcome.toLowerCase()}
                      </span>
                    </td>
                    <td>{attempt.statusCode ?? '—'}</td>
                    <td className="break" title={attempt.errorDetail ?? ''}>
                      {attempt.errorDetail ?? attempt.errorClass ?? '—'}
                    </td>
                    <td>{attempt.durationMs === null ? '—' : `${attempt.durationMs} ms`}</td>
                    <td title={formatTime(attempt.startedAt)}>{formatTime(attempt.startedAt)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </details>
      )}
    </article>
  )
}

/** The element id a citation points at, or null when the kind has no row of its own. */
function evidenceId(evidence: DiagnosisEvidence): string | null {
  switch (evidence.kind) {
    case 'EVENT':
      return 'event'
    case 'ROUTING_RUN':
      return 'routing'
    case 'DECISION':
      return `decision-${evidence.ref}`
    case 'DELIVERY':
      return `delivery-${evidence.ref}`
    case 'ATTEMPT':
      return `attempt-${evidence.ref}`
    case 'METRIC':
      return 'diagnosis-facts'
    default:
      return null
  }
}

function newKey(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) return crypto.randomUUID()
  return `replay-${Date.now()}-${Math.random().toString(16).slice(2)}`
}
