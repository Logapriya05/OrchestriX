import type { ValidationError } from './api.ts'

const STATUS_CLASS: Record<string, string> = {
  COMPLETED: 'ok', SUCCEEDED: 'ok', PUBLISHED: 'ok', PENDING_REVIEW: 'info', ACCEPTED: 'ok', APPROVED: 'ok', VALIDATED: 'info',
  RUNNING: 'info', READY: 'info', PENDING: 'muted', BLOCKED: 'muted', DRAFT: 'muted', ARCHIVED: 'muted',
  WAITING_FOR_APPROVAL: 'warn', RETRY_WAIT: 'warn', INVALID: 'warn',
  FAILED: 'bad', TIMED_OUT: 'bad', CANCELLED: 'muted', REJECTED: 'bad', EXPIRED: 'bad',
  ALIVE: 'ok', NOT_RESPONDING: 'bad',
}

export function StatusBadge({ status }: { status: string }) {
  return <span className={`pill ${STATUS_CLASS[status] ?? 'muted'}`}>{status.replaceAll('_', ' ')}</span>
}

export function ErrorList({ errors }: { errors: unknown[] | null | undefined }) {
  if (!errors || errors.length === 0) return null
  return (
    <ul className="errors">
      {errors.map((e, i) => {
        if (typeof e === 'string') return <li key={i}>{e}</li>
        const v = e as ValidationError
        return (
          <li key={i}>
            <code>{v.code}</code> {v.path ? <span className="muted">{v.path}: </span> : null}{v.message}
          </li>
        )
      })}
    </ul>
  )
}

export function Json({ value }: { value: unknown }) {
  if (value === null || value === undefined) return <span className="muted">—</span>
  return <pre className="json">{JSON.stringify(value, null, 2)}</pre>
}
