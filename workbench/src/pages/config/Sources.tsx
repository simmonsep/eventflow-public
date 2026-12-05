import { useCallback, useMemo, useState } from 'react'
import { api } from '../../api'
import type { CreatedSource, Source, User } from '../../types'
import { formatBytes } from '../../format'
import { useAsync } from '../../hooks'
import { Card, CopyButton, Dialog, Empty, ErrorNote, Field, Loading, Notice } from '../../ui'

const PUBLIC_BASE_KEY = 'eventflow.publicBase'

/**
 * Sources, and the one thing an operator actually needs from them: a working ingest address.
 *
 * <p>Two addresses are shown because two different callers exist. The browser's origin is where
 * <em>this</em> machine sees the API, which is what a loopback or an SSH-forwarded session uses.
 * A third party that posts a webhook cannot reach that address; it needs a public base, and the
 * page asks for one instead of guessing. Guessing wrong produces a source that looks configured and
 * receives nothing.</p>
 */
export default function SourcesPage({ user }: { user: User }) {
  const canOperate = user.role === 'ADMIN'
  const load = useCallback((signal: AbortSignal) => api.sources(signal), [])
  const { data, error, loading, reload } = useAsync(load, [])
  const [created, setCreated] = useState<CreatedSource | null>(null)
  const [connect, setConnect] = useState<Source | null>(null)
  const [actionError, setActionError] = useState<Error | null>(null)
  const [publicBase, setPublicBase] = useState(() => {
    try {
      return sessionStorage.getItem(PUBLIC_BASE_KEY) ?? ''
    } catch {
      return ''
    }
  })

  const rememberBase = (value: string) => {
    setPublicBase(value)
    try {
      if (value) sessionStorage.setItem(PUBLIC_BASE_KEY, value)
      else sessionStorage.removeItem(PUBLIC_BASE_KEY)
    } catch {
      // A browser that refuses storage still gets the addresses for this page.
    }
  }

  const localOrigin = window.location.origin
  const base = normaliseBase(publicBase)

  return (
    <div className="stack">
      {!canOperate && (
        <Notice tone="info" title="Read-only">
          <span>Your role can see sources and their addresses. Creating one needs an admin account.</span>
        </Notice>
      )}
      {error && <ErrorNote error={error} onRetry={() => reload()} />}
      {actionError && <ErrorNote error={actionError} />}

      {created && (
        <CreatedPanel
          created={created}
          localOrigin={localOrigin}
          publicBase={base}
          onDismiss={() => setCreated(null)}
        />
      )}

      <Card
        title="Sources"
        description="A source is an inbound endpoint with its own signing secret. The key is part of the URL, so it is global."
        actions={
          <button type="button" className="ghost small" onClick={() => reload()} disabled={loading}>
            Refresh
          </button>
        }
      >
        <div className="form-grid" style={{ marginBottom: 14 }}>
          <Field
            label="Public callback base (optional)"
            hint={
              base
                ? `Third parties should post to ${base}/api/v1/ingest/<key>.`
                : 'Fill this in when a sender outside this machine has to reach the ingest endpoint.'
            }
            grow
          >
            <input
              value={publicBase}
              onChange={(event) => rememberBase(event.target.value)}
              placeholder="https://events.example.com"
              inputMode="url"
              autoCapitalize="off"
              spellCheck={false}
            />
          </Field>
          <Field label="This browser sees the API at" hint="Used for the loopback and SSH-forwarded case.">
            <input value={localOrigin} readOnly />
          </Field>
        </div>

        {loading && !data ? (
          <Loading label="Loading sources" rows={3} />
        ) : !data || data.length === 0 ? (
          <Empty
            title="No source is configured"
            hint="Create one below, or let the seeder create the demo source. Without a source nothing can be accepted."
          />
        ) : (
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Key</th>
                  <th>Adapter</th>
                  <th>Ingest path</th>
                  <th className="num">Tolerance</th>
                  <th className="num">Max body</th>
                  <th>State</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {data.map((source) => (
                  <tr key={source.id}>
                    <td>
                      <code>{source.sourceKey}</code>
                      <span className="cell-sub">{source.name}</span>
                    </td>
                    <td>{source.adapter}</td>
                    <td className="break">
                      <code>{source.ingestPath}</code>
                    </td>
                    <td className="num">{source.timestampToleranceSeconds}s</td>
                    <td className="num">{formatBytes(source.maxPayloadBytes)}</td>
                    <td>
                      {source.enabled ? <span className="badge ok">enabled</span> : <span className="badge bad">disabled</span>}
                    </td>
                    <td className="right">
                      <button type="button" className="ghost small" onClick={() => setConnect(source)}>
                        Connect
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <p className="muted small" style={{ marginTop: 10 }}>
          Signing secrets are stored encrypted and are never readable again. If one is lost, create a new
          source and point the sender at it — rotating a secret in place is not offered yet, because it
          breaks every sender at once.
        </p>
        <p className="muted small" style={{ marginTop: 6 }}>
          Duplicates are detected by the pair (source, <code>X-EventFlow-Idempotency-Key</code>) and hold for
          as long as that event row exists — there is no time window. A repeated key with the same body
          returns the original <code>eventId</code>; the same key with a different body is a <code>409</code>
          and the stored event is left alone. Retention removes the row, and the key becomes usable again.
        </p>
      </Card>

      {canOperate && (
        <Card title="Add a source" description="The signing secret is returned once, in the response to this form.">
          <SourceForm
            onCreated={(next) => {
              setCreated(next)
              reload()
            }}
            onError={setActionError}
          />
        </Card>
      )}

      {connect && (
        <ConnectDialog
          source={connect}
          localOrigin={localOrigin}
          publicBase={base}
          onClose={() => setConnect(null)}
        />
      )}
    </div>
  )
}

function CreatedPanel({
  created,
  localOrigin,
  publicBase,
  onDismiss,
}: {
  created: CreatedSource
  localOrigin: string
  publicBase: string
  onDismiss: () => void
}) {
  const local = localOrigin + created.source.ingestPath
  const remote = publicBase ? publicBase + created.source.ingestPath : ''
  return (
    <Card
      tone="raised"
      title={`Source ${created.source.sourceKey} created`}
      description="This is the only time the secret is shown. Copy it before you leave this page."
      actions={
        <button type="button" className="ghost small" onClick={onDismiss}>
          Dismiss
        </button>
      }
    >
      <div className="secret-row">
        <code className="secret">{created.secret}</code>
        <CopyButton value={created.secret} label="Copy secret" id="secret" />
      </div>

      <dl className="definitions">
        <div>
          <dt>Post here, from this machine</dt>
          <dd className="break">
            <code>{local}</code> <CopyButton value={local} label="Copy" id="local-url" />
          </dd>
        </div>
        {remote && (
          <div>
            <dt>Post here, from a third party</dt>
            <dd className="break">
              <code>{remote}</code> <CopyButton value={remote} label="Copy" id="remote-url" />
            </dd>
          </div>
        )}
      </dl>

      <CurlExample url={remote || local} adapter={created.source.adapter} />
    </Card>
  )
}

function ConnectDialog({
  source,
  localOrigin,
  publicBase,
  onClose,
}: {
  source: Source
  localOrigin: string
  publicBase: string
  onClose: () => void
}) {
  const local = localOrigin + source.ingestPath
  const remote = publicBase ? publicBase + source.ingestPath : ''
  return (
    <Dialog
      wide
      title={`Connect ${source.sourceKey}`}
      description="The sender signs the raw body; EventFlow verifies it before anything is stored."
      onClose={onClose}
      footer={
        <button type="button" className="ghost" onClick={onClose}>
          Close
        </button>
      }
    >
      <dl className="definitions">
        <div>
          <dt>From this machine</dt>
          <dd className="break">
            <code>{local}</code> <CopyButton value={local} label="Copy" id="connect-local" />
          </dd>
        </div>
        {remote ? (
          <div>
            <dt>From a third party</dt>
            <dd className="break">
              <code>{remote}</code> <CopyButton value={remote} label="Copy" id="connect-remote" />
            </dd>
          </div>
        ) : (
          <div>
            <dt>From a third party</dt>
            <dd className="muted">
              This page has no public base. Set one above before handing this address to a sender that is
              not on this host.
            </dd>
          </div>
        )}
      </dl>

      <CurlExample url={remote || local} adapter={source.adapter} />

      <p className="muted small">
        The secret cannot be read back. If you no longer have it, create a new source and move the sender
        to it.
      </p>
    </Dialog>
  )
}

/**
 * A runnable example, not a description of one.
 *
 * <p>The signature is <code>t=&lt;unix&gt;,v1=hex(hmac_sha256(t + "." + body))</code> with the source's
 * secret. Both adapters require an idempotency key and an event type, and they call the header
 * differently — showing the wrong one produces a 400 that blames the signature.</p>
 */
function CurlExample({ url, adapter }: { url: string; adapter: string }) {
  const isGithub = adapter === 'GITHUB'
  const script = useMemo(() => {
    if (isGithub) {
      return [
        '# GitHub sends these headers itself; the secret is the one entered in the webhook settings.',
        `curl -X POST '${url}' \\`,
        "  -H 'Content-Type: application/json' \\",
        "  -H 'X-GitHub-Event: push' \\",
        "  -H 'X-GitHub-Delivery: 11111111-2222-3333-4444-555555555555' \\",
        "  -H 'X-Hub-Signature-256: sha256=<hmac of the body>' \\",
        `  -d '{"ref":"refs/heads/main"}'`,
      ].join('\n')
    }
    return [
      '# ts and sig are what EventFlow verifies; SECRET is the value shown when the source was created.',
      `BODY='{"eventType":"ci.failed","environment":"prod"}'`,
      'TS=$(date +%s)',
      'SIG=$(printf \'%s.%s\' "$TS" "$BODY" | openssl dgst -sha256 -hmac "$SECRET" -hex | sed \'s/.*= //\')',
      `curl -X POST '${url}' \\`,
      "  -H 'Content-Type: application/json' \\",
      '  -H "X-EventFlow-Signature: t=$TS,v1=$SIG" \\',
      '  -H "X-EventFlow-Idempotency-Key: $(uuidgen)" \\',
      '  -H "X-EventFlow-Event-Type: ci.failed" \\',
      '  --data "$BODY"',
    ].join('\n')
  }, [url, isGithub])

  return (
    <div className="stack tight">
      <div className="code-head">
        <span className="muted small">{isGithub ? 'GitHub webhook' : 'Signed request'} (body signing)</span>
        <CopyButton value={script} label="Copy example" id="curl" />
      </div>
      <pre className="payload">{script}</pre>
    </div>
  )
}

function SourceForm({
  onCreated,
  onError,
}: {
  onCreated: (created: CreatedSource) => void
  onError: (error: Error) => void
}) {
  const [sourceKey, setSourceKey] = useState('')
  const [name, setName] = useState('')
  const [adapter, setAdapter] = useState('GENERIC')
  const [tolerance, setTolerance] = useState('300')
  const [maxBytes, setMaxBytes] = useState('1048576')
  const [busy, setBusy] = useState(false)

  return (
    <form
      className="create-form"
      onSubmit={async (event) => {
        event.preventDefault()
        setBusy(true)
        try {
          const created = await api.createSource({
            sourceKey: sourceKey.trim(),
            name: name.trim() || sourceKey.trim(),
            adapter,
            timestampToleranceSeconds: Number(tolerance) || undefined,
            maxPayloadBytes: Number(maxBytes) || undefined,
          })
          onCreated(created)
          setSourceKey('')
          setName('')
        } catch (failure) {
          onError(failure as Error)
        } finally {
          setBusy(false)
        }
      }}
    >
      <div className="form-grid">
        <Field label="Key" hint="Lower case, part of the URL.">
          <input
            value={sourceKey}
            onChange={(event) => setSourceKey(event.target.value)}
            required
            placeholder="partner-webhook"
            autoCapitalize="off"
            spellCheck={false}
          />
        </Field>
        <Field label="Name">
          <input value={name} onChange={(event) => setName(event.target.value)} placeholder="Partner webhook" />
        </Field>
        <Field label="Adapter" hint="GITHUB uses X-Hub-Signature-256 instead of the timestamped form.">
          <select value={adapter} onChange={(event) => setAdapter(event.target.value)}>
            <option value="GENERIC">GENERIC</option>
            <option value="GITHUB">GITHUB</option>
          </select>
        </Field>
      </div>

      <details className="advanced">
        <summary>Advanced</summary>
        <div className="form-grid" style={{ marginTop: 12 }}>
          <Field label="Timestamp tolerance (s)" hint="How far a signature timestamp may drift.">
            <input type="number" min={1} value={tolerance} onChange={(event) => setTolerance(event.target.value)} />
          </Field>
          <Field label="Max body (bytes)">
            <input type="number" min={1} value={maxBytes} onChange={(event) => setMaxBytes(event.target.value)} />
          </Field>
        </div>
      </details>

      <div className="form-actions">
        <button type="submit" className="primary" disabled={busy}>
          {busy ? 'Creating…' : 'Create source'}
        </button>
        <span className="muted small">The secret is returned once; it cannot be read later.</span>
      </div>
    </form>
  )
}

function normaliseBase(value: string): string {
  const trimmed = value.trim().replace(/\/+$/, '')
  if (!trimmed) return ''
  return /^https?:\/\//i.test(trimmed) ? trimmed : `https://${trimmed}`
}
