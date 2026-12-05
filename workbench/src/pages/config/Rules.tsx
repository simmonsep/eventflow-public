import { useCallback, useMemo, useState } from 'react'
import { api, type RuleInput } from '../../api'
import type { Rule, RulePreview, Source, Target, User } from '../../types'
import { useAsync } from '../../hooks'
import { Card, Dialog, Empty, ErrorNote, Field, Loading, Notice } from '../../ui'

interface ConfigData {
  rules: Rule[]
  targets: Target[]
  sources: Source[]
}

export default function RulesPage({ user }: { user: User }) {
  const canOperate = user.role === 'ADMIN'
  const load = useCallback(async (signal: AbortSignal): Promise<ConfigData> => {
    const [rules, targets, sources] = await Promise.all([
      api.rules(signal),
      api.targets(signal),
      api.sources(signal),
    ])
    return { rules, targets, sources }
  }, [])
  const { data, error, loading, reload } = useAsync(load, [])

  const [editing, setEditing] = useState<Rule | 'new' | null>(null)
  const [notice, setNotice] = useState<string | null>(null)
  const [actionError, setActionError] = useState<Error | null>(null)
  const [toggling, setToggling] = useState<string | null>(null)

  async function toggle(rule: Rule) {
    setToggling(rule.id)
    setActionError(null)
    try {
      // The whole rule goes back, not just `enabled`: the endpoint writes what it receives, and a
      // body with one field would silently reset the conditions it left out.
      const body = toInput(rule)
      const result = await api.updateRule(rule.id, { ...body, enabled: !rule.enabled })
      setNotice(
        `${rule.name} is now ${rule.enabled ? 'disabled' : 'enabled'} (v${result.version}). ` +
          'Events already routed keep the version they used.',
      )
      await reload({ quiet: true })
    } catch (failure) {
      setActionError(failure as Error)
    } finally {
      setToggling(null)
    }
  }

  if (loading && !data) return <Loading label="Loading rules" rows={4} />
  if (error && !data) return <ErrorNote error={error} onRetry={() => reload()} />
  if (!data) return null

  return (
    <div className="stack">
      {!canOperate && (
        <Notice tone="info" title="Read-only">
          <span>Your role can read rules and run a preview. Saving a rule needs an admin account.</span>
        </Notice>
      )}
      {error && <ErrorNote error={error} onRetry={() => reload()} />}
      {actionError && <ErrorNote error={actionError} />}
      {notice && (
        <Notice tone="ok" action={<button type="button" className="subtle small" onClick={() => setNotice(null)}>Dismiss</button>}>
          <span>{notice}</span>
        </Notice>
      )}

      <Card
        title="Rules"
        description="All matching rules apply. Two rules aiming at the same target still produce one delivery, and each decision keeps the rule version it used."
        actions={
          canOperate ? (
            <button type="button" className="primary small" onClick={() => setEditing('new')} disabled={data.targets.length === 0}>
              New rule
            </button>
          ) : undefined
        }
      >
        {data.rules.length === 0 ? (
          <Empty
            title="No rule yet"
            hint="Without a rule, events are accepted and stored but never delivered. An event that matched nothing can be replayed once a rule exists."
            action={
              canOperate && data.targets.length > 0 ? (
                <button type="button" className="ghost small" onClick={() => setEditing('new')}>
                  Create the first rule
                </button>
              ) : data.targets.length === 0 ? (
                <span className="muted small">Create a target first: a rule has to point somewhere.</span>
              ) : undefined
            }
          />
        ) : (
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>Rule</th>
                  <th className="num">Priority</th>
                  <th>Event type</th>
                  <th>Source</th>
                  <th>Payload</th>
                  <th>Target</th>
                  <th className="num">Version</th>
                  <th>State</th>
                  <th />
                </tr>
              </thead>
              <tbody>
                {data.rules.map((rule) => (
                  <tr key={rule.id}>
                    <td>
                      {rule.name}
                      <span className="cell-sub mono">{rule.id.slice(0, 8)}</span>
                    </td>
                    <td className="num">{rule.priority}</td>
                    <td>
                      <code>{rule.matchEventType ?? '*'}</code>
                    </td>
                    <td>
                      {rule.matchSourceId ? (
                        <code>{sourceKeyOf(data.sources, rule.matchSourceId)}</code>
                      ) : (
                        <span className="muted">any</span>
                      )}
                    </td>
                    <td className="small">{describePayload(rule.matchPayload)}</td>
                    <td>
                      <code>{rule.targetKey ?? '—'}</code>
                    </td>
                    <td className="num">v{rule.version}</td>
                    <td>
                      {rule.enabled ? <span className="badge ok">enabled</span> : <span className="badge idle">disabled</span>}
                    </td>
                    <td className="right">
                      <div className="row-actions">
                        <button
                          type="button"
                          className="ghost small"
                          disabled={!canOperate}
                          onClick={() => setEditing(rule)}
                        >
                          Edit
                        </button>
                        <button
                          type="button"
                          className="ghost small"
                          disabled={!canOperate || toggling === rule.id}
                          onClick={() => toggle(rule)}
                          title="Saving sends every field, so nothing is reset by accident"
                        >
                          {toggling === rule.id ? '…' : rule.enabled ? 'Disable' : 'Enable'}
                        </button>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <p className="muted small" style={{ marginTop: 10 }}>
          Editing a rule bumps its version. A decision already written keeps the version it used, so an
          old route stays explainable after the rule changes.
        </p>
      </Card>

      <PreviewCard sources={data.sources} />

      {editing && (
        <RuleEditor
          rule={editing === 'new' ? null : editing}
          data={data}
          onClose={() => setEditing(null)}
          onSaved={async (message) => {
            setEditing(null)
            setNotice(message)
            await reload({ quiet: true })
          }}
          onError={setActionError}
        />
      )}
    </div>
  )
}

/* --- editor ---------------------------------------------------------------------------- */

interface Condition {
  key: string
  value: string
}

function RuleEditor({
  rule,
  data,
  onClose,
  onSaved,
  onError,
}: {
  rule: Rule | null
  data: ConfigData
  onClose: () => void
  onSaved: (message: string) => void
  onError: (error: Error) => void
}) {
  const [name, setName] = useState(rule?.name ?? '')
  const [priority, setPriority] = useState(String(rule?.priority ?? 100))
  const [eventType, setEventType] = useState(rule?.matchEventType ?? '')
  const [sourceId, setSourceId] = useState(rule?.matchSourceId ?? '')
  const [targetKey, setTargetKey] = useState(rule?.targetKey ?? data.targets[0]?.targetKey ?? '')
  const [enabled, setEnabled] = useState(rule?.enabled ?? true)
  const [conditions, setConditions] = useState<Condition[]>(() => rowsOf(rule?.matchPayload))
  const [busy, setBusy] = useState(false)
  const [localError, setLocalError] = useState<string | null>(null)

  const conditionError = useMemo(() => validateConditions(conditions), [conditions])

  async function save(event: React.FormEvent) {
    event.preventDefault()
    setLocalError(null)
    if (conditionError) {
      setLocalError(conditionError)
      return
    }
    if (!targetKey) {
      setLocalError('Choose a target: a rule without one matches and delivers nowhere.')
      return
    }
    setBusy(true)
    try {
      const body: RuleInput = {
        name: name.trim(),
        priority: Number(priority) || 100,
        enabled,
        matchSourceId: sourceId || null,
        matchEventType: eventType.trim() ? eventType.trim() : null,
        matchPayload: payloadOf(conditions),
        targetKey,
      }
      if (rule) {
        const result = await api.updateRule(rule.id, body)
        onSaved(`${body.name} saved as v${result.version}. New events use it; old decisions keep the version they used.`)
      } else {
        const created = await api.createRule(body)
        onSaved(
          `${created.name} created (v${created.version}). It applies to new events — replay an old one to apply it retroactively.`,
        )
      }
    } catch (failure) {
      onError(failure as Error)
      setBusy(false)
    }
  }

  return (
    <Dialog
      wide
      title={rule ? `Edit ${rule.name}` : 'New rule'}
      description={
        rule
          ? `Currently at v${rule.version}. Saving sends every field and bumps the version.`
          : 'A rule names a source (or any), an event type pattern, optional payload conditions, and a target.'
      }
      onClose={onClose}
      footer={
        <>
          <button type="button" className="ghost" onClick={onClose}>
            Cancel
          </button>
          <button type="submit" form="rule-form" className="primary" disabled={busy}>
            {busy ? 'Saving…' : rule ? 'Save rule' : 'Create rule'}
          </button>
        </>
      }
    >
      <form id="rule-form" onSubmit={save} className="stack tight">
        <div className="form-grid">
          <Field label="Name">
            <input value={name} onChange={(event) => setName(event.target.value)} required placeholder="CI failures to on-call" />
          </Field>
          <Field label="Priority" hint="Lower numbers are evaluated first. All matches still apply.">
            <input type="number" min={1} value={priority} onChange={(event) => setPriority(event.target.value)} />
          </Field>
          <Field label="Event type" hint="Exact, or one wildcard: ci.* or *.failed. Blank matches any type.">
            <input
              value={eventType}
              onChange={(event) => setEventType(event.target.value)}
              placeholder="ci.*"
              autoCapitalize="off"
              spellCheck={false}
            />
          </Field>
          <Field label="Source" hint="Blank matches events from any source in this workspace.">
            <select value={sourceId} onChange={(event) => setSourceId(event.target.value)}>
              <option value="">Any source</option>
              {data.sources.map((source) => (
                <option key={source.id} value={source.id}>
                  {source.sourceKey}
                </option>
              ))}
            </select>
          </Field>
          <Field label="Target">
            <select value={targetKey} onChange={(event) => setTargetKey(event.target.value)} required>
              {data.targets.map((target) => (
                <option key={target.id} value={target.targetKey}>
                  {target.targetKey}
                  {target.enabled ? '' : ' (disabled)'}
                </option>
              ))}
            </select>
          </Field>
          <label className="checkline" style={{ alignSelf: 'end', paddingBottom: 8 }}>
            <input type="checkbox" checked={enabled} onChange={(event) => setEnabled(event.target.checked)} />
            Enabled
          </label>
        </div>

        <div>
          <div className="code-head">
            <span className="field-label">Payload conditions</span>
            <button
              type="button"
              className="ghost small"
              onClick={() => setConditions([...conditions, { key: '', value: '' }])}
            >
              Add condition
            </button>
          </div>
          <p className="muted small" style={{ margin: '4px 0 8px' }}>
            Equality on a dotted path, for example <code>environment</code> = <code>prod</code>. Values are
            compared as text, so a number matches its literal form. Empty means “any payload”.
          </p>
          {conditions.length === 0 ? (
            <p className="muted small">No condition: every event of the chosen type matches.</p>
          ) : (
            <div className="stack tight">
              {conditions.map((condition, index) => (
                <div className="condition-row" key={index}>
                  <input
                    value={condition.key}
                    onChange={(event) => replace(conditions, setConditions, index, { ...condition, key: event.target.value })}
                    placeholder="environment"
                    aria-label={`Path ${index + 1}`}
                    autoCapitalize="off"
                    spellCheck={false}
                  />
                  <span className="muted">=</span>
                  <input
                    value={condition.value}
                    onChange={(event) => replace(conditions, setConditions, index, { ...condition, value: event.target.value })}
                    placeholder="prod"
                    aria-label={`Value ${index + 1}`}
                  />
                  <button
                    type="button"
                    className="ghost small"
                    onClick={() => setConditions(conditions.filter((_, position) => position !== index))}
                    aria-label={`Remove condition ${index + 1}`}
                  >
                    Remove
                  </button>
                </div>
              ))}
            </div>
          )}
        </div>

        {localError && <p className="field-error">{localError}</p>}
      </form>
    </Dialog>
  )
}

/* --- preview --------------------------------------------------------------------------- */

/**
 * The preview evaluates the saved, enabled rules — never the form above.
 *
 * <p>It says so on the card, because a preview that silently included unsaved edits would be a
 * promise the consumer does not keep. Same rule set, same matcher, same workspace.</p>
 */
function PreviewCard({ sources }: { sources: Source[] }) {
  const [sourceKey, setSourceKey] = useState('')
  const [eventType, setEventType] = useState('ci.failed')
  const [payloadText, setPayloadText] = useState('{\n  "environment": "prod"\n}')
  const [result, setResult] = useState<RulePreview | null>(null)
  const [error, setError] = useState<Error | null>(null)
  const [localError, setLocalError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  async function run(event: React.FormEvent) {
    event.preventDefault()
    setLocalError(null)
    setError(null)
    let payload: unknown
    try {
      payload = payloadText.trim() ? JSON.parse(payloadText) : {}
    } catch {
      setLocalError('The sample payload is not valid JSON.')
      return
    }
    setBusy(true)
    try {
      setResult(await api.previewRules({ sourceKey: sourceKey || undefined, eventType, payload }))
    } catch (failure) {
      setError(failure as Error)
      setResult(null)
    } finally {
      setBusy(false)
    }
  }

  return (
    <Card
      title="Preview"
      description="What the saved, enabled rules of this workspace would do to a sample event. Unsaved edits above are not included."
    >
      <form onSubmit={run} className="stack tight">
        <div className="form-grid">
          <Field label="Source">
            <select value={sourceKey} onChange={(event) => setSourceKey(event.target.value)}>
              <option value="">Any source</option>
              {sources.map((source) => (
                <option key={source.id} value={source.sourceKey}>
                  {source.sourceKey}
                </option>
              ))}
            </select>
          </Field>
          <Field label="Event type">
            <input
              value={eventType}
              onChange={(event) => setEventType(event.target.value)}
              placeholder="ci.failed"
              autoCapitalize="off"
              spellCheck={false}
            />
          </Field>
        </div>
        <Field label="Sample payload" hint="JSON. Dotted paths are resolved against this object.">
          <textarea value={payloadText} onChange={(event) => setPayloadText(event.target.value)} rows={5} />
        </Field>
        <div className="form-actions" style={{ marginTop: 0 }}>
          <button type="submit" className="ghost" disabled={busy}>
            {busy ? 'Evaluating…' : 'Run preview'}
          </button>
        </div>
      </form>

      {localError && <p className="field-error">{localError}</p>}
      {error && <ErrorNote error={error} />}

      {result && (
        <div className="stack tight" style={{ marginTop: 12 }}>
          <Notice tone={result.rulesMatched > 0 ? 'ok' : 'warn'} title={result.rulesMatched > 0 ? `${result.rulesMatched} of ${result.rulesEvaluated} rules match` : 'No rule matches this sample'}>
            <span>
              {result.targets.length > 0
                ? `Would be delivered to: ${result.targets.join(', ')}.`
                : 'Nothing would be delivered. The event would still be accepted and stored.'}
            </span>
          </Notice>

          {result.rows.length === 0 ? (
            <Empty title="No enabled rule in this workspace" hint="The preview evaluates saved rules only; add one above." />
          ) : (
            <div className="table-wrap">
              <table className="table compact">
                <thead>
                  <tr>
                    <th>Rule</th>
                    <th className="num">Version</th>
                    <th>Target</th>
                    <th>Result</th>
                    <th>Reason</th>
                  </tr>
                </thead>
                <tbody>
                  {result.rows.map((row) => (
                    <tr key={row.ruleId}>
                      <td>{row.rule}</td>
                      <td className="num">v{row.version}</td>
                      <td>
                        <code>{row.targetKey}</code>
                      </td>
                      <td>
                        {row.matched ? <span className="badge ok">matched</span> : <span className="badge idle">no match</span>}
                      </td>
                      <td className="muted small">{row.reason}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </div>
      )}
    </Card>
  )
}

/* --- helpers --------------------------------------------------------------------------- */

function toInput(rule: Rule): RuleInput {
  return {
    name: rule.name,
    priority: rule.priority,
    enabled: rule.enabled,
    matchSourceId: rule.matchSourceId,
    matchEventType: rule.matchEventType,
    matchPayload: payloadOf(rowsOf(rule.matchPayload) ?? []),
    targetKey: rule.targetKey ?? '',
  }
}

/** The stored form is a JSON object; the editor edits it as rows of path and value. */
function rowsOf(json: string | null | undefined): Condition[] {
  if (!json) return []
  try {
    const parsed = JSON.parse(json) as Record<string, unknown>
    return Object.entries(parsed).map(([key, value]) => ({
      key,
      value: typeof value === 'string' ? value : String(value),
    }))
  } catch {
    // A rule written by hand with invalid JSON must stay editable; the server refuses to match it,
    // and the operator can see that here rather than losing the text.
    return [{ key: '', value: json }]
  }
}

function payloadOf(conditions: Condition[]): Record<string, string> | null {
  const entries = conditions
    .map((condition) => ({ key: condition.key.trim(), value: condition.value }))
    .filter((condition) => condition.key !== '')
  if (entries.length === 0) return null
  return Object.fromEntries(entries.map((condition) => [condition.key, condition.value]))
}

function validateConditions(conditions: Condition[]): string | null {
  const keys = conditions.map((condition) => condition.key.trim()).filter(Boolean)
  if (keys.some((key) => key.includes(' '))) {
    return 'A payload path cannot contain spaces; use dotted segments such as a.b.'
  }
  if (new Set(keys).size !== keys.length) {
    return 'The same payload path appears twice; the second would overwrite the first.'
  }
  return null
}

function describePayload(json: string | null): string {
  const rows = rowsOf(json)
  if (!rows || rows.length === 0) return 'any'
  return rows.map((row) => `${row.key}=${row.value}`).join(', ')
}

function sourceKeyOf(sources: Source[], id: string): string {
  return sources.find((source) => source.id === id)?.sourceKey ?? id.slice(0, 8)
}

function replace(
  conditions: Condition[],
  set: (next: Condition[]) => void,
  index: number,
  value: Condition,
): void {
  set(conditions.map((condition, position) => (position === index ? value : condition)))
}
