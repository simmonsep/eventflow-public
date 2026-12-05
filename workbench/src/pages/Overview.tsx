import { useCallback, useState } from 'react'
import { api } from '../api'
import type { User } from '../types'
import { formatAge, formatPercent, formatRelative, formatTime } from '../format'
import { useAsync, useDocumentTitle, usePolling } from '../hooks'
import { deliveryHref } from '../router'
import { Card, Empty, ErrorNote, Loading, Notice, PageHeader, Stat, StatusBadge } from '../ui'

export default function Overview({ user }: { user: User }) {
  useDocumentTitle('Overview')

  const load = useCallback((signal: AbortSignal) => api.overview(signal), [])
  const { data, error, loading, refreshing, updatedAt, reload, mutate } = useAsync(load, [])
  const [backgroundError, setBackgroundError] = useState<Error | null>(null)

  // A dashboard that is already on screen refreshes itself. It stops when the tab is hidden and
  // gives up after ten minutes, at which point the timestamp and the Refresh button take over.
  usePolling(
    async (signal) => {
      try {
        const next = await api.overview(signal)
        mutate(() => next)
        setBackgroundError(null)
      } catch (failure) {
        if (signal.aborted) return
        setBackgroundError(failure as Error)
        throw failure
      }
    },
    Boolean(data),
    { intervalMs: 20_000, maxMs: 600_000 },
  )

  if (loading && !data) return <Loading label="Loading the workspace" rows={4} />
  if (error && !data) return <ErrorNote error={error} onRetry={() => reload()} />
  if (!data) return null

  const stats = data.stats
  const empty = stats.accepted24h === 0 && stats.pendingDeliveries === 0 && stats.failedDeliveries === 0
  const attention = stats.failedDeliveries > 0

  return (
    <div className="stack">
      <PageHeader
        title="Delivery health"
        lead={`${user.workspaceSlug} workspace · counts are shown with the window they are measured over`}
        actions={
          <button type="button" className="ghost" onClick={() => reload()} disabled={refreshing}>
            {refreshing ? 'Refreshing…' : 'Refresh'}
          </button>
        }
      />

      {error && <ErrorNote error={error} onRetry={() => reload()} compact />}
      {!error && backgroundError && (
        <ErrorNote error={backgroundError} onRetry={() => reload()} compact />
      )}

      <div className="stat-grid">
        <Stat
          label="Accepted · 24h"
          value={String(stats.accepted24h)}
          hint={`${stats.noRoute24h} matched no rule`}
          caption="Events received in the last 24 hours"
        />
        <Stat
          label="Delivery success · 24h"
          value={stats.successRate24h === null ? '—' : formatPercent(stats.successRate24h)}
          hint={
            stats.successRate24h === null
              ? 'no completed delivery yet'
              : `${stats.succeeded24h} delivered · ${stats.failed24h} failed`
          }
          tone={
            stats.successRate24h !== null && stats.successRate24h < 0.9 ? 'warn' : 'ok'
          }
          caption="Terminal deliveries in the window; retrying ones are not counted"
        />
        <Stat
          label="Waiting now"
          value={String(stats.pendingDeliveries)}
          hint={stats.oldestPendingSeconds > 0 ? `most overdue ${formatAge(stats.oldestPendingSeconds)}` : 'nothing overdue'}
          tone={stats.pendingDeliveries > 0 ? 'info' : undefined}
          caption="Current count, by scheduled attempt time"
        />
        <Stat
          label="Terminal failures"
          value={String(stats.failedDeliveries)}
          hint={attention ? 'need a retry or a replay' : 'nothing is stuck'}
          tone={attention ? 'bad' : undefined}
          caption="Current count across all time"
        />
      </div>

      {attention && (
        <Notice
          tone="bad"
          title={`${stats.failedDeliveries} delivery${stats.failedDeliveries === 1 ? '' : 'ies'} gave up`}
          action={
            <a className="inline-link" href="#/events">
              Open the inbox
            </a>
          }
        >
          <span>
            A delivery reaches this state after its own attempt limit. The event is still here; the
            delivery can be retried with the same id, or replayed as a new one.
          </span>
        </Notice>
      )}

      <Card
        title="Recent failures"
        description="The five most recently failed deliveries. Opening one goes straight to its row on the event page."
      >
        {data.recentFailures.length === 0 ? (
          <Empty
            title="No delivery is in a failed state"
            hint="Everything that was routed has been delivered, or is still being retried."
          />
        ) : (
          <>
            <div className="table-wrap only-desktop">
              <table className="table">
                <thead>
                  <tr>
                    <th>Event</th>
                    <th>Target</th>
                    <th className="num">Attempts</th>
                    <th>Last response</th>
                    <th>When</th>
                    <th />
                  </tr>
                </thead>
                <tbody>
                  {data.recentFailures.map((failure) => (
                    <tr key={failure.deliveryId}>
                      <td>
                        <a href={deliveryHref(failure.eventId, failure.deliveryId)}>
                          <code>{failure.eventType}</code>
                        </a>
                        <span className="cell-sub mono">{failure.eventId.slice(0, 8)}</span>
                      </td>
                      <td>
                        <code>{failure.targetKey}</code>
                      </td>
                      <td className="num">{failure.attempts}</td>
                      <td className="error-text break">
                        {failure.lastStatusCode ?? '—'}
                        {failure.lastError ? ` · ${failure.lastError}` : ''}
                      </td>
                      <td title={formatTime(failure.updatedAt)}>{formatRelative(failure.updatedAt)}</td>
                      <td className="right">
                        <a href={deliveryHref(failure.eventId, failure.deliveryId)}>Open</a>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <div className="event-cards only-mobile">
              {data.recentFailures.map((failure) => (
                <a className="event-card" key={failure.deliveryId} href={deliveryHref(failure.eventId, failure.deliveryId)}>
                  <div className="event-card-top">
                    <span className="event-card-type">{failure.eventType}</span>
                    <StatusBadge status="FAILED" />
                  </div>
                  <div className="event-card-meta">
                    <span>target {failure.targetKey}</span>
                    <span>{failure.attempts} attempts</span>
                    <span>{formatRelative(failure.updatedAt)}</span>
                  </div>
                  {failure.lastError && <p className="error-text small break">{failure.lastError}</p>}
                </a>
              ))}
            </div>
          </>
        )}
      </Card>

      <div className="card-grid">
        <Card title="Configuration" description="What this workspace can receive and where it sends.">
          <ul className="facts">
            <li>
              <span>Enabled sources</span>
              <strong>{stats.sources}</strong>
            </li>
            <li>
              <span>Enabled targets</span>
              <strong>{stats.targets}</strong>
            </li>
            <li>
              <span>Enabled rules</span>
              <strong>{stats.rules}</strong>
            </li>
            <li>
              <span>Events with no matching rule · 24h</span>
              <strong>{stats.noRoute24h}</strong>
            </li>
          </ul>
          <a className="inline-link" href="#/config/sources">
            Manage configuration →
          </a>
        </Card>

        <Card title="How these numbers are counted">
          <dl className="definitions">
            <div>
              <dt>Accepted</dt>
              <dd>Events whose received time falls in the last 24 hours, matched or not.</dd>
            </div>
            <div>
              <dt>Delivery success</dt>
              <dd>
                Delivered ÷ (delivered + failed) among deliveries that reached a terminal state in the
                window. A delivery still retrying is excluded, so a receiver that is down shows up as
                failures rather than as missing evidence. “—” means no delivery finished yet.
              </dd>
            </div>
            <div>
              <dt>Waiting now</dt>
              <dd>
                Deliveries in a pending state at this moment — not a 24-hour figure. The age is measured
                from the scheduled attempt time, so it is a lateness, not an age.
              </dd>
            </div>
            <div>
              <dt>Terminal failures</dt>
              <dd>
                Deliveries in a failed state right now, across all time. Each one can be retried with
                the same id, or replayed as a new delivery.
              </dd>
            </div>
          </dl>
          <p className="muted small" style={{ marginTop: 12 }}>
            The outbox backlog and Kafka lag are not shown here: they are host-wide numbers, and this
            card would imply they belong to one workspace.
          </p>
        </Card>
      </div>

      {empty && (
        <Card title="Nothing has arrived yet">
          <Empty
            title="The inbox is empty"
            hint="Send a signed request to /api/v1/ingest/<sourceKey>. The event appears here as soon as it is accepted."
            action={
              <a className="inline-link" href="#/config/sources">
                See a source's ingest address →
              </a>
            }
          />
        </Card>
      )}

      <p className="muted small">
        {updatedAt ? `Last read at ${formatTime(new Date(updatedAt).toISOString())}.` : ''}
      </p>
    </div>
  )
}
