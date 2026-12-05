/**
 * Theme preference: light, dark, or whatever the operating system says.
 *
 * <p>Three states, not two. A toggle that only swaps light for dark throws away the user's system
 * setting the first time they touch it, and then they have to remember to put it back. "System"
 * is the default and stays available.</p>
 *
 * <p>The preference is the only thing this application writes to `localStorage`. It is not
 * sensitive, and it has to survive a reload to be a preference. Tokens stay in `sessionStorage`;
 * payloads and secrets are never persisted at all.</p>
 */

export type ThemeMode = 'light' | 'dark' | 'system'

const STORAGE_KEY = 'eventflow.theme'
const DARK_QUERY = '(prefers-color-scheme: dark)'

export function readTheme(): ThemeMode {
  try {
    const value = localStorage.getItem(STORAGE_KEY)
    return value === 'light' || value === 'dark' || value === 'system' ? value : 'system'
  } catch {
    // A browser that refuses storage still gets a usable page; it just forgets the choice.
    return 'system'
  }
}

function resolve(mode: ThemeMode): 'light' | 'dark' {
  if (mode !== 'system') return mode
  return window.matchMedia?.(DARK_QUERY).matches ? 'dark' : 'light'
}

export function applyTheme(mode: ThemeMode): void {
  const root = document.documentElement
  root.dataset.theme = resolve(mode)
  root.dataset.themeMode = mode
  try {
    localStorage.setItem(STORAGE_KEY, mode)
  } catch {
    // Ignored on purpose: the theme is applied for this page even when it cannot be remembered.
  }
}

/** Applies the stored theme and follows the system while the mode is "system". */
export function watchTheme(onChange: (mode: ThemeMode) => void): () => void {
  const mode = readTheme()
  applyTheme(mode)
  onChange(mode)

  const media = window.matchMedia?.(DARK_QUERY)
  if (!media) return () => {}
  const listener = () => {
    if (readTheme() === 'system') {
      const resolved = media.matches ? 'dark' : 'light'
      document.documentElement.dataset.theme = resolved
    }
  }
  media.addEventListener('change', listener)
  return () => media.removeEventListener('change', listener)
}

export function nextTheme(mode: ThemeMode): ThemeMode {
  if (mode === 'system') return 'light'
  if (mode === 'light') return 'dark'
  return 'system'
}

export function themeLabel(mode: ThemeMode): string {
  if (mode === 'system') return 'Theme: system'
  return mode === 'dark' ? 'Theme: dark' : 'Theme: light'
}
