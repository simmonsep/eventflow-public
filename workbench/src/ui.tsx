import { useId, useRef, type ReactNode } from 'react'
import { useCopy, useDialogFocus } from './hooks'

export function cx(...parts: Array<string | false | null | undefined>): string {
  return parts.filter(Boolean).join(' ')
}

/* --- structure ------------------------------------------------------------------------- */

export function PageHeader({
  title,
  lead,
  actions,
  back,
}: {
  title: ReactNode
  lead?: ReactNode
  actions?: ReactNode
  back?: { href: string; label: string }
}) {
  return (
    <header className="page-head">
      <div className="page-head-text">
        {back && (
          <a className="back" href={back.href}>
            <span aria-hidden="true">←</span> {back.label}
          </a>
        )}
        <h1>{title}</h1>
        {lead && <p className="lead">{lead}</p>}
      </div>
      {actions && <div className="head-actions">{actions}</div>}
    </header>
  )
}

export function Card({
  title,
  description,
  actions,
  children,
  id,
  tone,
}: {
  title?: ReactNode
  description?: ReactNode
  actions?: ReactNode
  children: ReactNode
  id?: string
  tone?: 'plain' | 'raised'
}) {
  const headingId = useId()
  return (
    <section className={cx('card', tone === 'raised' && 'raised')} id={id} aria-labelledby={title ? headingId : undefined}>
      {(title || actions) && (
        <header className="card-head">
          {title && (
            <div className="card-head-text">
              <h2 id={headingId}>{title}</h2>
              {description && <p className="card-desc">{description}</p>}
            </div>
          )}
          {actions && <div className="card-actions">{actions}</div>}
        </header>
      )}
      {children}
    </section>
  )
}

/* --- data display ---------------------------------------------------------------------- */

export function Stat({
  label,
  value,
  hint,
  caption,
  tone,
}: {
  label: string
  value: string
  hint?: string
  caption?: string
  tone?: 'ok' | 'warn' | 'bad' | 'info'
}) {
  return (
    <div className={cx('stat', tone)}>
      <span className="stat-label">{label}</span>
      <strong className="stat-value">{value}</strong>
      {hint && <span className="stat-hint">{hint}</span>}
      {caption && <span className="stat-caption">{caption}</span>}
    </div>
  )
}

const STATUS_TONE: Record<string, string> = {
  ACCEPTED: 'info',
  ROUTED: 'ok',
  REJECTED: 'bad',
  PENDING: 'idle',
  DELIVERING: 'info',
  SUCCEEDED: 'ok',
  FAILED: 'bad',
  CANCELLED: 'warn',
  QUEUED: 'idle',
  RUNNING: 'info',
  DEGRADED: 'warn',
}

const STATUS_TEXT: Record<string, string> = {
  ACCEPTED: 'accepted · awaiting routing',
  ROUTED: 'routed',
  REJECTED: 'rejected',
  PENDING: 'waiting to retry',
  DELIVERING: 'delivering',
  SUCCEEDED: 'delivered',
  FAILED: 'failed',
  CANCELLED: 'cancelled',
  QUEUED: 'queued',
  RUNNING: 'running',
  DEGRADED: 'degraded',
}

/** Status is a word first and a colour second: colour alone is not a label. */
export function StatusBadge({ status, compact }: { status: string; compact?: boolean }) {
  const tone = STATUS_TONE[status] ?? 'idle'
  const text = STATUS_TEXT[status] ?? status.toLowerCase()
  return (
    <span className={cx('badge', tone)} title={status}>
      {compact ? status.toLowerCase() : text}
    </span>
  )
}

export function Badge({ tone = 'idle', children }: { tone?: string; children: ReactNode }) {
  return <span className={cx('badge', tone)}>{children}</span>
}

export function Empty({ title, hint, action }: { title: string; hint?: ReactNode; action?: ReactNode }) {
  return (
    <div className="empty">
      <p className="empty-title">{title}</p>
      {hint && <span className="empty-hint">{hint}</span>}
      {action && <div className="empty-action">{action}</div>}
    </div>
  )
}

export function Loading({ label = 'Loading…', rows = 3 }: { label?: string; rows?: number }) {
  return (
    <div className="loading" aria-live="polite" aria-busy="true">
      <span className="sr-only">{label}</span>
      {Array.from({ length: rows }, (_, index) => (
        <span key={index} className="skeleton" style={{ width: `${92 - index * 14}%` }} />
      ))}
    </div>
  )
}

export function Notice({
  tone = 'info',
  title,
  children,
  action,
}: {
  tone?: 'info' | 'ok' | 'warn' | 'bad'
  title?: ReactNode
  children?: ReactNode
  action?: ReactNode
}) {
  return (
    <div className={cx('notice', tone)} role={tone === 'bad' ? 'alert' : 'status'}>
      <div className="notice-text">
        {title && <strong>{title}</strong>}
        {children}
      </div>
      {action && <div className="notice-action">{action}</div>}
    </div>
  )
}

/**
 * One error, described by what the person can do about it.
 *
 * <p>A 403 is not a 401 and must not sign anybody out; a network failure is not a permission
 * problem; a 409 is a fact about the delivery, not a bug. The mapping is here so every screen says
 * the same thing about the same status.</p>
 */
export function ErrorNote({ error, onRetry, compact }: { error: Error; onRetry?: () => void; compact?: boolean }) {
  const status = (error as { status?: number }).status ?? 0
  const title =
    status === 401
      ? 'Your session ended'
      : status === 403
        ? 'Your role cannot do this'
        : status === 404
          ? 'Not found'
          : status === 409
            ? 'That was refused by the server'
            : status === 0
              ? 'Cannot reach the API'
              : status >= 500
                ? 'The server failed'
                : 'Request failed'
  const hint =
    status === 403
      ? 'You are still signed in. Reading stays available; this action needs an admin account.'
      : status === 0
        ? 'The network dropped or the API is restarting. Nothing was confirmed either way.'
        : undefined

  return (
    <div className={cx('error-note', compact && 'compact')} role="alert">
      <div className="error-note-text">
        <strong>{title}</strong>
        <span>{error.message}</span>
        {hint && <span className="error-note-hint">{hint}</span>}
      </div>
      {onRetry && (
        <button type="button" className="ghost small" onClick={onRetry}>
          Try again
        </button>
      )}
    </div>
  )
}

/* --- forms ----------------------------------------------------------------------------- */

export function Field({
  label,
  hint,
  error,
  children,
  grow,
}: {
  label: string
  hint?: ReactNode
  error?: string | null
  children: ReactNode
  grow?: boolean
}) {
  return (
    <label className={cx('field', grow && 'grow', error && 'has-error')}>
      <span className="field-label">{label}</span>
      {children}
      {hint && !error && <span className="field-hint">{hint}</span>}
      {error && <span className="field-error">{error}</span>}
    </label>
  )
}

export function CopyButton({ value, label = 'Copy', id }: { value: string; label?: string; id?: string }) {
  const { copied, copy } = useCopy()
  const isCopied = copied === (id ?? 'default')
  return (
    <button type="button" className="ghost small" onClick={() => copy(value, id)}>
      {isCopied ? 'Copied' : label}
    </button>
  )
}

export function Tabs({
  items,
  current,
}: {
  items: Array<{ href: string; label: string; count?: number }>
  current: string
}) {
  return (
    <nav className="tabs" aria-label="Configuration sections">
      {items.map((item) => (
        <a
          key={item.href}
          href={item.href}
          className={cx('tab', item.href === current && 'active')}
          aria-current={item.href === current ? 'page' : undefined}
        >
          {item.label}
          {typeof item.count === 'number' && <span className="tab-count">{item.count}</span>}
        </a>
      ))}
    </nav>
  )
}

/* --- overlays -------------------------------------------------------------------------- */

/**
 * A dialog on a desktop and a bottom sheet on a phone.
 *
 * <p>Same markup, different placement: on a narrow screen it rises from the bottom so the
 * confirmation button is under a thumb and above the home indicator, which is where the safe-area
 * padding comes from.</p>
 */
export function Dialog({
  title,
  description,
  children,
  footer,
  onClose,
  wide,
}: {
  title: string
  description?: ReactNode
  children: ReactNode
  footer?: ReactNode
  onClose: () => void
  wide?: boolean
}) {
  const headingId = useId()
  const descriptionId = useId()
  const ref = useDialogFocus(onClose)
  const backdrop = useRef<HTMLDivElement | null>(null)

  return (
    <div
      className="dialog-backdrop"
      ref={backdrop}
      onMouseDown={(event) => {
        if (event.target === backdrop.current) onClose()
      }}
    >
      <div
        className={cx('dialog', wide && 'wide')}
        role="dialog"
        aria-modal="true"
        aria-labelledby={headingId}
        aria-describedby={description ? descriptionId : undefined}
        ref={ref}
      >
        <div className="dialog-grip" aria-hidden="true" />
        <header className="dialog-head">
          <h2 id={headingId}>{title}</h2>
          <button type="button" className="icon-button" onClick={onClose} aria-label="Close">
            <span aria-hidden="true">✕</span>
          </button>
        </header>
        {description && (
          <p className="dialog-desc" id={descriptionId}>
            {description}
          </p>
        )}
        <div className="dialog-body">{children}</div>
        {footer && <footer className="dialog-foot">{footer}</footer>}
      </div>
    </div>
  )
}
