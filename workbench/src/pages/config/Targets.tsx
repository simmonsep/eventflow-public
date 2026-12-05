import { useCallback, useState } from 'react'
import { api } from '../../api'
import type { CreatedTarget, Target, User } from '../../types'
import { useAsync } from '../../hooks'
import { Card, CopyButton, Empty, ErrorNote, Field, Loading, Notice } from '../../ui'

const BODY_MODES = [
  { value: 'ENVELOPE', label: 'ENVELOPE — event metadata plus the payload' },
  { value: 'PAYLOAD', label: 'PAYLOAD — the payload alone, unchanged' },
] as const

export default function TargetsPage({ user }: { user: User }) {
  const canOperate = user.role === 'ADMIN'
  const load = useCallback((signal: AbortSignal) => api.targets(signal), [])
  const { data, error, loading, reload } = useAsync(load, [])
  const [created, setCreated] = useState<CreatedTarget | null>(null)
  const [actionError, setActionError] = useState<Error | null>(null)
  const [toggling, setToggling] = useState<string | null>(null)

  async function toggle(target: Target) {
    setToggling(target.targetKey)
    setActionError(null)
    try {
      await api.setTargetEnabled(target.targetKey, !target.enabled)
      // Re-read instead of assuming: the server is the one that decides, and a list that shows an
      // optimistic state can disagree with what the worker will do.
      await reload({ quiet: true })
    } catch (failure) {
      setActionError(failure as Error)
    } finally {
      setToggling(null)
    }
  }

  return (
    <div className="stack">
      {!canOperate && (
        <Notice tone="info" title="Read-only">
          <span>Your role can inspect targets. Creating and pausing them needs an admin account.</span>
        </Notice>
      )}
      {error && <ErrorNote error={error} onRetry={() => reload()} />}
      {actionError && <ErrorNote error={actionError} />}

      {created && (
        <Card
          tone="raised"
          title={`Target ${created.targetKey} created`}
          description="The signing secret is shown once. EventFlow uses it to sign every delivery to this target."
          actions={
            <button type="button" className="ghost small" onClick={() => setCreated(null)}>
              Dismiss
            </button>
          }
        >
          <div className="secret-row">
            <code className="secret">{created.secret}</code>
            <CopyButton value={created.secret} label="Copy secret" id="target-secret" />
          </div>
          <p className="muted small">
            The receiver verifies <code>X-EventFlow-Signature</code> with this value. Losing it means
            creating a new target: the value cannot be read back.
          </p>
        </Card>
      )}

      <Card
        title="Targets"
        description="Where matching events are delivered. Each target has its own attempt limit, timeout and concurrency."
        actions={
          <button type="button" className="ghost small" onClick={() => reload()} disabled={loading}>
            Refresh
          </button>
        }
      >
        {loading && !data ? (
          <Loading label="Loading targets" rows={3} />
        ) : !data || data.length === 0 ? (
          <Empty
            title="No target yet"
            hint="A target is the HTTP endpoint EventFlow calls for a matching event. Without one, events are routed to nothing."
          />
        ) : (
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Key</th>
                  <th>URL</th>
                  <th>Body</th>
                  <th>Auth</th>
                  <th className="num">Conc.</th>
                  <th className="num">Timeout</th>
                  <th className="num">Attempts</th>
                  <th>State</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {data.map((target) => (
                  <tr key={target.id}>
                    <td>
                      <code>{target.targetKey}</code>
                      <span className="cell-sub">{target.name}</span>
                    </td>
                    <td className="break" title={target.url}>
                      {target.url}
                    </td>
                    <td>
                      <span className="badge idle">{target.bodyMode.toLowerCase()}</span>
                    </td>
                    <td>
                      {target.authHeaderName ? (
                        <code>{target.authHeaderName}</code>
                      ) : (
                        <span className="muted">none</span>
                      )}
                    </td>
                    <td className="num">{target.maxConcurrency}</td>
                    <td className="num">{target.timeoutMs} ms</td>
                    <td className="num">{target.maxAttempts}</td>
                    <td>
                      {target.enabled ? <span className="badge ok">enabled</span> : <span className="badge bad">disabled</span>}
                    </td>
                    <td className="right">
                      <button
                        type="button"
                        className="ghost small"
                        disabled={!canOperate || toggling === target.targetKey}
                        onClick={() => toggle(target)}
                        title={
                          canOperate
                            ? target.enabled
                              ? 'Pause this target: new deliveries wait, nothing is deleted'
                              : 'Resume this target'
                            : 'Your role cannot change targets'
                        }
                      >
                        {toggling === target.targetKey ? '…' : target.enabled ? 'Disable' : 'Enable'}
                      </button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <p className="muted small" style={{ marginTop: 10 }}>
          Disabling a target stops new calls to it; deliveries already recorded keep their state. The URL is
          checked against the outbound policy when it is created: plain HTTP and private addresses are refused
          unless this host allowlists them.
        </p>
      </Card>

      {canOperate && (
        <Card title="Add a target" description="The URL is validated now, not on the first event.">
          <TargetForm
            onCreated={(next) => {
              setCreated(next)
              reload()
            }}
            onError={setActionError}
          />
        </Card>
      )}
    </div>
  )
}

function TargetForm({
  onCreated,
  onError,
}: {
  onCreated: (target: CreatedTarget) => void
  onError: (error: Error) => void
}) {
  const [targetKey, setTargetKey] = useState('')
  const [name, setName] = useState('')
  const [url, setUrl] = useState('')
  const [maxAttempts, setMaxAttempts] = useState('5')
  const [timeoutMs, setTimeoutMs] = useState('5000')
  const [maxConcurrency, setMaxConcurrency] = useState('4')
  const [bodyMode, setBodyMode] = useState<'ENVELOPE' | 'PAYLOAD'>('ENVELOPE')
  const [authHeaderName, setAuthHeaderName] = useState('')
  const [authHeaderValue, setAuthHeaderValue] = useState('')
  const [busy, setBusy] = useState(false)
  const [localError, setLocalError] = useState<string | null>(null)

  return (
    <form
      className="create-form"
      onSubmit={async (event) => {
        event.preventDefault()
        setLocalError(null)
        if (authHeaderName.trim() && !authHeaderValue.trim()) {
          setLocalError('A header name needs a value; the server will refuse one without the other.')
          return
        }
        setBusy(true)
        try {
          const created = await api.createTarget({
            targetKey: targetKey.trim(),
            name: name.trim() || targetKey.trim(),
            url: url.trim(),
            maxAttempts: Number(maxAttempts) || 5,
            timeoutMs: Number(timeoutMs) || 5000,
            maxConcurrency: Number(maxConcurrency) || undefined,
            bodyMode,
            authHeaderName: authHeaderName.trim() || null,
            authHeaderValue: authHeaderValue ? authHeaderValue : null,
          })
          onCreated(created)
          // The secret is in the response and nowhere else; clearing the credential fields keeps it
          // out of the component state as soon as the form is done with it.
          setTargetKey('')
          setName('')
          setUrl('')
          setAuthHeaderName('')
          setAuthHeaderValue('')
        } catch (failure) {
          onError(failure as Error)
        } finally {
          setBusy(false)
        }
      }}
    >
      <div className="form-grid">
        <Field label="Key">
          <input
            value={targetKey}
            onChange={(event) => setTargetKey(event.target.value)}
            required
            placeholder="ci-receiver"
            autoCapitalize="off"
            spellCheck={false}
          />
        </Field>
        <Field label="Name">
          <input value={name} onChange={(event) => setName(event.target.value)} placeholder="CI receiver" />
        </Field>
        <Field label="URL" hint="https only unless the host allowlists otherwise." grow>
          <input
            value={url}
            onChange={(event) => setUrl(event.target.value)}
            required
            placeholder="https://example.com/hook"
            inputMode="url"
            autoCapitalize="off"
            spellCheck={false}
          />
        </Field>
        <Field label="Attempts">
          <input
            type="number"
            min={1}
            max={50}
            value={maxAttempts}
            onChange={(event) => setMaxAttempts(event.target.value)}
          />
        </Field>
        <Field label="Timeout (ms)">
          <input
            type="number"
            min={100}
            max={60000}
            value={timeoutMs}
            onChange={(event) => setTimeoutMs(event.target.value)}
          />
        </Field>
      </div>

      <details className="advanced">
        <summary>Advanced</summary>
        <div className="form-grid" style={{ marginTop: 12 }}>
          <Field label="Max concurrency" hint="How many deliveries to this target may run at once.">
            <input
              type="number"
              min={1}
              max={64}
              value={maxConcurrency}
              onChange={(event) => setMaxConcurrency(event.target.value)}
            />
          </Field>
          <Field label="Body mode" hint="PAYLOAD sends the event body alone; ENVELOPE wraps it with metadata.">
            <select value={bodyMode} onChange={(event) => setBodyMode(event.target.value as 'ENVELOPE' | 'PAYLOAD')}>
              {BODY_MODES.map((mode) => (
                <option key={mode.value} value={mode.value}>
                  {mode.label}
                </option>
              ))}
            </select>
          </Field>
          <Field label="Auth header name" hint="Optional. Sent on every call; the value is stored encrypted.">
            <input
              value={authHeaderName}
              onChange={(event) => setAuthHeaderName(event.target.value)}
              placeholder="Authorization"
              autoCapitalize="off"
              spellCheck={false}
            />
          </Field>
          <Field label="Auth header value" hint="Write-only. It is never returned by any read.">
            <input
              value={authHeaderValue}
              onChange={(event) => setAuthHeaderValue(event.target.value)}
              placeholder="Bearer …"
              type="password"
              autoComplete="off"
            />
          </Field>
        </div>
        <p className="muted small" style={{ marginTop: 8 }}>
          <code>Host</code>, <code>Content-Length</code> and anything starting with <code>X-EventFlow-</code>{' '}
          are refused as header names: the client owns those, and overwriting the signature would make a
          delivery unverifiable.
        </p>
      </details>

      {localError && <p className="field-error" style={{ marginTop: 8 }}>{localError}</p>}

      <div className="form-actions">
        <button type="submit" className="primary" disabled={busy}>
          {busy ? 'Creating…' : 'Create target'}
        </button>
        <span className="muted small">The signing secret is returned once, with the created target.</span>
      </div>
    </form>
  )
}
