import { useCallback, useEffect, useState } from 'react'
import { api } from '../api'
import type { EventRow, Source } from '../types'
import { formatBytes, formatRelative, formatTime } from '../format'
import { useDocumentTitle } from '../hooks'
import { href, navigate, type Route } from '../router'
import { Card, Empty, ErrorNote, Field, Loading, PageHeader, StatusBadge } from '../ui'

const STATUS_OPTIONS = [
  { value: '', label: 'Any status' },
  { value: 'ACCEPTED', label: 'accepted — stored, not routed yet' },
  { value: 'ROUTED', label: 'routed — rules were evaluated' },
  { value: 'REJECTED', label: 'rejected — refused at ingress' },
]

interface Filters {
  source: string
  status: string
  type: string
}

function filtersFrom(route: Route): Filters {
  return {
    source: route.query.get('source') ?? '',
    status: route.query.get('status') ?? '',
    type: route.query.get('type') ?? '',
  }
}

export default function Inbox({ route }: { route: Route }) {
  useDocumentTitle('Events')
  const applied = filtersFrom(route)
  const [draft, setDraft] = useState<Filters>(applied)
  const [sources, setSources] = useState<Source[]>([])
  const [rows, setRows] = useState<EventRow[]>([])
  const [cursor, setCursor] = useState<string | null>(null)
  const [loading, setLoading] = useState(true)
  const [loadingMore, setLoadingMore] = useState(false)
  const [error, setError] = useState<Error | null>(null)
  const [moreError, setMoreError] = useState<Error | null>(null)

  // The URL is the only place the filters live, so the back button, a reload and a shared link all
  // land on the same list. The inputs are a draft until Apply is pressed.
  useEffect(() => {
    setDraft(filtersFrom(route))
  }, [route])

  useEffect(() => {
    api.sources().then(setSources).catch(() => setSources([]))
  }, [])

  const loadPage = useCallback(
    async (signal: AbortSignal, before: string | null) => {
      return api.events(
        {
          sourceKey: applied.source || undefined,
          status: applied.status || undefined,
          eventType: applied.type || undefined,
          before,
        },
        signal,
      )
    },
    [applied.source, applied.status, applied.type],
  )

  useEffect(() => {
    const controller = new AbortController()
    let live = true
    setLoading(true)
    setError(null)
    setMoreError(null)
    loadPage(controller.signal, null)
      .then((page) => {
        if (!live) return
        setRows(page.events)
        setCursor(page.nextBefore)
      })
      .catch((failure: unknown) => {
        if (!live || controller.signal.aborted) return
        setError(failure as Error)
        setRows([])
        setCursor(null)
      })
      .finally(() => {
        if (live) setLoading(false)
      })
    return () => {
      live = false
      controller.abort()
    }
  }, [loadPage])

  const apply = (next: Filters) => {
    navigate(href('/events', { source: next.source, status: next.status, type: next.type }))
  }

  const filtered = applied.source !== '' || applied.status !== '' || applied.type !== ''

  const loadMore = () => {
    if (!cursor) return
    setLoadingMore(true)
    setMoreError(null)
    loadPage(new AbortController().signal, cursor)
      .then((page) => {
        setRows((current) => [...current, ...page.events])
        setCursor(page.nextBefore)
      })
      .catch((failure: unknown) => setMoreError(failure as Error))
      .finally(() => setLoadingMore(false))
  }

  return (
    <div className="stack">
      <PageHeader
        title="Event inbox"
        lead="Every accepted event, newest first, with what routing did to it."
        actions={
          <button
            type="button"
            className="ghost"
            onClick={() => apply(applied)}
            disabled={loading}
          >
            Refresh
          </button>
        }
      />

      <Card>
        <form
          className="filters"
          onSubmit={(event) => {
            event.preventDefault()
            apply(draft)
          }}
        >
          <Field label="Source">
            <select value={draft.source} onChange={(event) => setDraft({ ...draft, source: event.target.value })}>
              <option value="">Any source</option>
              {sources.map((source) => (
                <option key={source.id} value={source.sourceKey}>
                  {source.sourceKey}
                </option>
              ))}
            </select>
          </Field>
          <Field label="Status">
            <select value={draft.status} onChange={(event) => setDraft({ ...draft, status: event.target.value })}>
              {STATUS_OPTIONS.map((option) => (
                <option key={option.value} value={option.value}>
                  {option.label}
                </option>
              ))}
            </select>
          </Field>
          <Field label="Event type" hint="exact, or one wildcard: ci.* / *.failed">
            <input
              value={draft.type}
              onChange={(event) => setDraft({ ...draft, type: event.target.value })}
              placeholder="ci.*"
              inputMode="text"
              autoCapitalize="off"
              autoCorrect="off"
              spellCheck={false}
            />
          </Field>
          <div className="filter-actions">
            <button type="submit" className="primary">
              Apply
            </button>
            <button
              type="button"
              className="ghost"
              onClick={() => {
                setDraft({ source: '', status: '', type: '' })
                apply({ source: '', status: '', type: '' })
              }}
            >
              Clear
            </button>
          </div>
        </form>

        {filtered && (
          <p className="muted small" style={{ marginTop: 10 }}>
            Showing {rows.length}
            {cursor ? '+' : ''} matching event{rows.length === 1 ? '' : 's'}. These filters live in the
            address bar, so a reload or the back button keeps them.
          </p>
        )}
      </Card>

      {error && <ErrorNote error={error} onRetry={() => apply(applied)} />}

      <Card title={filtered ? 'Matching events' : 'Latest events'}>
        {loading ? (
          <Loading label="Loading events" rows={4} />
        ) : rows.length === 0 ? (
          <Empty
            title={filtered ? 'No event matches these filters' : 'No event has been accepted yet'}
            hint={
              filtered
                ? 'Clear the filters to see everything in this workspace.'
                : 'A signed request to /api/v1/ingest/<sourceKey> appears here immediately.'
            }
          />
        ) : (
          <>
            <div className="table-wrap only-desktop">
              <table className="table">
                <thead>
                  <tr>
                    <th>Received</th>
                    <th>Event type</th>
                    <th>Source</th>
                    <th>Status</th>
                    <th className="num">Rules</th>
                    <th>Deliveries</th>
                    <th className="num">Size</th>
                  </tr>
                </thead>
                <tbody>
                  {rows.map((row) => (
                    <tr key={row.id}>
                      <td title={formatTime(row.receivedAt)}>
                        <a href={href(`/events/${row.id}`)}>{formatRelative(row.receivedAt)}</a>
                      </td>
                      <td>
                        <code>{row.eventType}</code>
                      </td>
                      <td>{row.sourceKey}</td>
                      <td>
                        <StatusBadge status={row.status} />
                      </td>
                      <td className="num">{row.matchedRules}</td>
                      <td>
                        {row.deliveries === 0 ? (
                          <span className="muted">none</span>
                        ) : (
                          <span className="pill-row">
                            <span>
                              {row.succeeded}/{row.deliveries} delivered
                            </span>
                            {row.failed > 0 && <span className="badge bad">{row.failed} failed</span>}
                            {row.pending > 0 && <span className="badge info">{row.pending} waiting</span>}
                          </span>
                        )}
                      </td>
                      <td className="num">{formatBytes(row.payloadBytes)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>

            <div className="event-cards only-mobile">
              {rows.map((row) => (
                <a className="event-card" key={row.id} href={href(`/events/${row.id}`)}>
                  <div className="event-card-top">
                    <span className="event-card-type">{row.eventType}</span>
                    <StatusBadge status={row.status} />
                  </div>
                  <div className="event-card-meta">
                    <span>{formatRelative(row.receivedAt)}</span>
                    <span>{row.sourceKey}</span>
                    <span>{formatBytes(row.payloadBytes)}</span>
                    <span>
                      {row.deliveries === 0
                        ? 'no delivery'
                        : `${row.succeeded}/${row.deliveries} delivered`}
                      {row.failed > 0 ? ` · ${row.failed} failed` : ''}
                      {row.pending > 0 ? ` · ${row.pending} waiting` : ''}
                    </span>
                  </div>
                </a>
              ))}
            </div>

            {cursor && (
              <div className="form-actions" style={{ justifyContent: 'center' }}>
                <button type="button" className="ghost" disabled={loadingMore} onClick={loadMore}>
                  {loadingMore ? 'Loading…' : 'Load more'}
                </button>
              </div>
            )}
            {moreError && <ErrorNote error={moreError} onRetry={loadMore} compact />}
          </>
        )}
      </Card>
    </div>
  )
}
