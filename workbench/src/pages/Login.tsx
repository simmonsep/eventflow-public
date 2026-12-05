import { useState } from 'react'
import { ApiError, api, setToken } from '../api'
import type { User } from '../types'
import { Field, Notice } from '../ui'

export default function Login({
  onLogin,
  expired = false,
}: {
  onLogin: (user: User) => void
  expired?: boolean
}) {
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  async function submit(event: React.FormEvent) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    try {
      const result = await api.login(username.trim(), password)
      setToken(result.token)
      onLogin(result.user)
    } catch (failure) {
      const status = (failure as ApiError).status
      setError(
        status === 429
          ? 'Too many failed attempts. Wait a few minutes before trying again.'
          : status === 401
            ? 'Wrong username or password.'
            : status === 0
              ? 'Cannot reach the API. Check the address and try again.'
              : ((failure as Error).message ?? 'Could not sign in.'),
      )
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="login-page">
      <form className="login-card" onSubmit={submit}>
        <div className="login-head">
          <span className="brand-mark" aria-hidden="true" />
          <div>
            <h1>EventFlow</h1>
            <p>Delivery workbench</p>
          </div>
        </div>

        {expired && (
          <Notice tone="warn" title="Your session ended">
            <span>Sign in again to continue. Nothing you had open was changed.</span>
          </Notice>
        )}

        <Field label="Username">
          <input
            value={username}
            onChange={(event) => setUsername(event.target.value)}
            autoComplete="username"
            autoFocus
            required
          />
        </Field>

        <Field label="Password">
          <input
            type="password"
            value={password}
            onChange={(event) => setPassword(event.target.value)}
            autoComplete="current-password"
            required
          />
        </Field>

        {error && (
          <p className="error-note compact" role="alert">
            <span>{error}</span>
          </p>
        )}

        <button type="submit" className="primary" disabled={busy}>
          {busy ? 'Signing in…' : 'Sign in'}
        </button>

        <p className="login-hint">
          Accounts are configured on the server. A viewer can read everything and change nothing.
        </p>
      </form>
    </div>
  )
}
