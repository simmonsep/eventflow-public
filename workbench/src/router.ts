import { useEffect, useState } from 'react'

/**
 * Hash routing.
 *
 * <p>The workbench is served by Spring Boot as a static page, so the server knows one route and the
 * browser knows the rest. Hash routing keeps deep links working without a fallback controller, and
 * it keeps the query — the filters, the focused delivery — inside the fragment, where a reload and
 * the back button both restore it.</p>
 *
 * <pre>
 *   #/                       overview
 *   #/events?source=&status= inbox, filters
 *   #/events/&lt;id&gt;?focus=delivery:&lt;id&gt;
 *   #/config/sources|targets|rules
 *   #/routing                old link, redirected to #/config/rules
 * </pre>
 */

export interface Route {
  /** Path segments after the `#`, decoded. `['']` for the root. */
  segments: string[]
  path: string
  query: URLSearchParams
  /** The fragment as it appears in `location.hash`, without the leading `#`. */
  raw: string
}

export function parseHash(hash: string): Route {
  const raw = hash.replace(/^#/, '') || '/'
  const [pathPart, queryPart] = raw.split('?')
  const path = pathPart || '/'
  const segments = path.split('/').filter(Boolean)
  return { segments, path, query: new URLSearchParams(queryPart ?? ''), raw }
}

export function useRoute(): Route {
  const [route, setRoute] = useState(() => parseHash(window.location.hash))
  useEffect(() => {
    const onChange = () => setRoute(parseHash(window.location.hash))
    window.addEventListener('hashchange', onChange)
    return () => window.removeEventListener('hashchange', onChange)
  }, [])
  return route
}

/** Builds a fragment from a path and the query values worth keeping in the URL. */
export function href(path: string, query?: Record<string, string | null | undefined>): string {
  const search = new URLSearchParams()
  for (const [key, value] of Object.entries(query ?? {})) {
    if (value !== undefined && value !== null && value !== '') search.set(key, value)
  }
  const suffix = search.toString()
  return `#${path}${suffix ? `?${suffix}` : ''}`
}

export function navigate(to: string, options: { replace?: boolean } = {}): void {
  if (window.location.hash === to) return
  if (options.replace) {
    const url = window.location.pathname + window.location.search + to
    window.history.replaceState(null, '', url)
    window.dispatchEvent(new HashChangeEvent('hashchange'))
  } else {
    window.location.hash = to
  }
}

/** The link to one delivery inside an event, used by the overview and by "copy link". */
export function deliveryHref(eventId: string, deliveryId: string): string {
  return href(`/events/${eventId}`, { focus: `delivery:${deliveryId}` })
}

export function absoluteUrl(fragment: string): string {
  return `${window.location.origin}${window.location.pathname}${fragment}`
}
