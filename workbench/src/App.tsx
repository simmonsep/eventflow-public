import { useCallback, useEffect, useState } from 'react'
import { ApiError, api, getToken, setToken, UNAUTHORIZED_EVENT } from './api'
import type { User } from './types'
import { applyTheme, nextTheme, readTheme, themeLabel, watchTheme, type ThemeMode } from './theme'
import { href, navigate, useRoute } from './router'
import Login from './pages/Login'
import Overview from './pages/Overview'
import Inbox from './pages/Inbox'
import EventDetailPage from './pages/EventDetail'
import Config from './pages/config/Config'
import { ErrorNote, Loading } from './ui'

const NAV = [
  { path: '/', label: 'Overview', icon: IconOverview },
  { path: '/events', label: 'Events', icon: IconInbox },
  { path: '/config', label: 'Configuration', icon: IconConfig },
]

export default function App() {
  const [user, setUser] = useState<User | null>(null)
  const [booting, setBooting] = useState(true)
  const [bootError, setBootError] = useState<Error | null>(null)
  const [expired, setExpired] = useState(false)
  const [theme, setTheme] = useState<ThemeMode>(() => readTheme())
  const route = useRoute()

  useEffect(() => watchTheme(setTheme), [])

  const restore = useCallback(() => {
    if (!getToken()) {
      setBooting(false)
      return
    }
    setBooting(true)
    setBootError(null)
    api
      .me()
      .then((next) => {
        setUser(next)
        setExpired(false)
      })
      .catch((error: unknown) => {
        const failure = error as ApiError
        if (failure?.status === 401) {
          // The token is dead. There is nothing to retry: show the login screen.
          setToken(null)
          setUser(null)
          setExpired(true)
        } else {
          // A network failure or a 5xx is not a reason to throw the session away. Keep the token
          // and offer a way back in, because the server is probably still the one that issued it.
          setBootError(error as Error)
        }
      })
      .finally(() => setBooting(false))
  }, [])

  useEffect(restore, [restore])

  useEffect(() => {
    const onUnauthorized = () => {
      setUser(null)
      setExpired(true)
    }
    window.addEventListener(UNAUTHORIZED_EVENT, onUnauthorized)
    return () => window.removeEventListener(UNAUTHORIZED_EVENT, onUnauthorized)
  }, [])

  // Old links keep working: #/routing was the only configuration page, and #/config alone has no
  // content of its own. Both are redirected rather than answered with "not found".
  useEffect(() => {
    if (!user) return
    if (route.segments[0] === 'routing') {
      navigate(href('/config/rules'), { replace: true })
    } else if (route.segments[0] === 'config' && !route.segments[1]) {
      navigate(href('/config/sources'), { replace: true })
    }
  }, [route, user])

  const logout = useCallback(() => {
    setToken(null)
    setUser(null)
    setExpired(false)
    window.location.hash = '#/'
  }, [])

  const cycleTheme = useCallback(() => {
    const next = nextTheme(theme)
    applyTheme(next)
    setTheme(next)
  }, [theme])

  if (booting) {
    return (
      <div className="boot">
        <Loading label="Restoring your session" rows={2} />
      </div>
    )
  }

  if (bootError) {
    return (
      <div className="boot">
        <div className="login-card">
          <div className="login-head">
            <span className="brand-mark" aria-hidden="true" />
            <div>
              <h1>EventFlow</h1>
              <p>The workbench could not start</p>
            </div>
          </div>
          <ErrorNote error={bootError} onRetry={restore} />
          <p className="login-hint">
            Your session was not discarded. If the API is restarting, try again in a moment.
          </p>
          <div className="form-actions">
            <button type="button" className="primary" onClick={restore}>
              Try again
            </button>
            <button type="button" className="ghost" onClick={logout}>
              Sign out
            </button>
          </div>
        </div>
      </div>
    )
  }

  if (!user) {
    return <Login onLogin={setUser} expired={expired} />
  }

  const section = route.segments[0] ?? ''
  const active = section === 'events' ? '/events' : section === 'config' ? '/config' : '/'

  return (
    <div className="app">
      <a className="skip-link" href="#main">
        Skip to content
      </a>

      <aside className="sidebar">
        <a className="brand" href="#/">
          <span className="brand-mark" aria-hidden="true" />
          <span className="brand-text">
            <span className="brand-name">EventFlow</span>
            <span className="brand-sub">Delivery workbench</span>
          </span>
        </a>

        <nav className="nav" aria-label="Sections">
          {NAV.map((item) => (
            <a
              key={item.path}
              className={`nav-link${active === item.path ? ' active' : ''}`}
              href={href(item.path)}
              aria-current={active === item.path ? 'page' : undefined}
              title={item.label}
            >
              <item.icon />
              <span className="nav-label">{item.label}</span>
            </a>
          ))}
        </nav>

        <div className="sidebar-foot">
          <div className="identity">
            <strong>{user.username}</strong>
            <span>
              {user.workspaceSlug} · {user.role.toLowerCase()}
            </span>
          </div>
          <div className="sidebar-actions">
            <button
              type="button"
              className="subtle small"
              onClick={cycleTheme}
              title={`${themeLabel(theme)} — click to change`}
              aria-label={themeLabel(theme)}
            >
              <ThemeIcon mode={theme} />
              <span className="label"> {theme === 'system' ? 'Auto' : theme === 'dark' ? 'Dark' : 'Light'}</span>
            </button>
            <button type="button" className="subtle small" onClick={logout} title="Sign out">
              <IconExit />
              <span className="label"> Sign out</span>
            </button>
          </div>
        </div>
      </aside>

      <div className="main">
        <div className="mobile-bar">
          <a className="brand" href="#/">
            <span className="brand-mark" aria-hidden="true" />
            <span className="brand-name">EventFlow</span>
          </a>
          <div className="mobile-bar-right">
            <span className="workspace-chip" title={`${user.username} · ${user.role.toLowerCase()}`}>
              {user.workspaceSlug}
            </span>
            <button
              type="button"
              className="icon-button"
              onClick={cycleTheme}
              aria-label={themeLabel(theme)}
              title={themeLabel(theme)}
            >
              <ThemeIcon mode={theme} />
            </button>
            <button type="button" className="icon-button" onClick={logout} aria-label="Sign out" title="Sign out">
              <IconExit />
            </button>
          </div>
        </div>

        <main id="main" className="content">
          {section === '' && <Overview user={user} />}
          {section === 'events' && route.segments.length === 1 && <Inbox route={route} />}
          {section === 'events' && route.segments.length === 2 && (
            <EventDetailPage eventId={route.segments[1]} route={route} canOperate={user.role === 'ADMIN'} />
          )}
          {section === 'config' && <Config route={route} user={user} />}
          {section !== '' && section !== 'events' && section !== 'config' && section !== 'routing' && (
            <div className="card">
              <h2>Not found</h2>
              <p className="muted">That page does not exist.</p>
              <p>
                <a href="#/">Back to the overview</a>
              </p>
            </div>
          )}
          {section === 'events' && route.segments.length > 2 && (
            <div className="card">
              <h2>Not found</h2>
              <p className="muted">An event link has one id after <code>/events/</code>.</p>
            </div>
          )}
        </main>

        <nav className="bottom-nav" aria-label="Sections">
          {NAV.map((item) => (
            <a
              key={item.path}
              href={href(item.path)}
              className={active === item.path ? 'active' : ''}
              aria-current={active === item.path ? 'page' : undefined}
            >
              <item.icon />
              {item.label}
            </a>
          ))}
        </nav>
      </div>
    </div>
  )
}

/* --- icons ---------------------------------------------------------------------------- */

/* Inline, currentColor, 20px box. An icon font would be one more file the static bundle has to
   carry, and these three shapes are the whole set. */

function svgProps() {
  return {
    className: 'nav-icon',
    viewBox: '0 0 24 24',
    fill: 'none',
    stroke: 'currentColor',
    strokeWidth: 1.7,
    strokeLinecap: 'round' as const,
    strokeLinejoin: 'round' as const,
    'aria-hidden': true,
  }
}

function IconOverview() {
  return (
    <svg {...svgProps()}>
      <rect x="3" y="3" width="7.5" height="7.5" rx="1.6" />
      <rect x="13.5" y="3" width="7.5" height="4.5" rx="1.6" />
      <rect x="13.5" y="10.5" width="7.5" height="10.5" rx="1.6" />
      <rect x="3" y="13.5" width="7.5" height="7.5" rx="1.6" />
    </svg>
  )
}

function IconInbox() {
  return (
    <svg {...svgProps()}>
      <path d="M3.5 13.5h4l1.5 2.5h6l1.5-2.5h4" />
      <path d="M3.5 13.5 6 4.8A1.5 1.5 0 0 1 7.4 3.7h9.2A1.5 1.5 0 0 1 18 4.8l2.5 8.7v3.7a2 2 0 0 1-2 2H5.5a2 2 0 0 1-2-2z" />
    </svg>
  )
}

function IconConfig() {
  return (
    <svg {...svgProps()}>
      <path d="M4 6h9M17 6h3M4 12h3M11 12h9M4 18h7M15 18h5" />
      <circle cx="15" cy="6" r="2" />
      <circle cx="9" cy="12" r="2" />
      <circle cx="13" cy="18" r="2" />
    </svg>
  )
}

function IconExit() {
  return (
    <svg {...svgProps()}>
      <path d="M15 4h3a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2h-3" />
      <path d="M10 8l-4 4 4 4M6 12h9" />
    </svg>
  )
}

function ThemeIcon({ mode }: { mode: ThemeMode }) {
  if (mode === 'dark') {
    return (
      <svg {...svgProps()}>
        <path d="M20 14.5A8 8 0 0 1 9.5 4a8.5 8.5 0 1 0 10.5 10.5z" />
      </svg>
    )
  }
  if (mode === 'light') {
    return (
      <svg {...svgProps()}>
        <circle cx="12" cy="12" r="4" />
        <path d="M12 2.5v2M12 19.5v2M2.5 12h2M19.5 12h2M5.2 5.2l1.4 1.4M17.4 17.4l1.4 1.4M18.8 5.2l-1.4 1.4M6.6 17.4 5.2 18.8" />
      </svg>
    )
  }
  return (
    <svg {...svgProps()}>
      <rect x="2.5" y="4" width="19" height="13" rx="2" />
      <path d="M8 20.5h8M12 17v3.5" />
    </svg>
  )
}
