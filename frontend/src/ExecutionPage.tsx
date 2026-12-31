import { useEffect, useState } from 'react'
import { api, errorText, formatTime, session, type Attempt, type Execution, type Role, type TimelineEntry, type User } from './api.ts'
import { Json, StatusBadge } from './common.tsx'
import { FlowDiagram } from './FlowDiagram.tsx'
import { navigate, useLoad } from './hooks.ts'
import { canStillChange, poll, TERMINAL } from './polling.ts'

// The demo accounts and their password are public and also shown on the sign-in page.
const DEMO_PARTNER: Record<string, string> = { 'admin@demo.local': 'member@demo.local', 'member@demo.local': 'admin@demo.local' }

export function ExecutionPage({ id, role, user, onSwitchUser }: { id: number; role: Role; user: User; onSwitchUser: (user: User) => void }) {
  const execution = useLoad(() => api.execution(id), [id])
  const timeline = useLoad(() => api.timeline(id), [id])
  // The other demo account can approve only what this one wrote, so the link needs the author.
  const demoPartner = DEMO_PARTNER[user.email]
  const workflowId = execution.data?.workflowId
  const workflow = useLoad(async () => demoPartner && workflowId ? api.workflow(workflowId) : null, [demoPartner, workflowId])
  const partnerCanApprove = workflow.data?.createdBy === user.id
  const [message, setMessage] = useState<string | null>(null)
  const [comment, setComment] = useState('')
  const [busy, setBusy] = useState(false)
  const canChange = execution.data !== null && canStillChange(execution.data)
  const { reload: reloadExecution } = execution
  const { reload: reloadTimeline } = timeline

  // The worker runs in the background, so ask again until nothing can change any more.
  useEffect(() => {
    if (!canChange) return
    return poll(() => {
      reloadExecution()
      reloadTimeline()
    })
  }, [canChange, reloadExecution, reloadTimeline])

  if (execution.loading) return <p className="muted">Loading…</p>
  if (execution.error || !execution.data) return <p className="error">{execution.error}</p>
  const e = execution.data
  const pending = e.approvals.filter((a) => a.status === 'PENDING')
  const isOperator = role === 'OPERATOR' || role === 'ADMIN'

  async function act(action: () => Promise<unknown>, done: string) {
    setBusy(true)
    setMessage(null)
    try {
      await action()
      setMessage(done)
      setComment('')
    } catch (err) {
      setMessage(errorText(err))
    } finally {
      setBusy(false)
      reloadExecution()
      reloadTimeline()
    }
  }

  async function switchTo(email: string) {
    await act(async () => {
      const result = await api.login(email, 'orchestrix-demo')
      await api.logout()
      session.save(result.token, session.workspace() ?? result.user.workspaces[0].id)
      onSwitchUser(result.user)
    }, `You are now ${email}.`)
  }

  return (
    <section className="stack">
      <div className="row between">
        <div>
          <button className="link" onClick={() => navigate(`#/workflows/${e.workflowId}`)}>← {e.workflowName}</button>
          <h2>Run #{e.id} <StatusBadge status={e.status} /></h2>
          <p className="muted">Version {e.versionNumber}{e.scheduledFor && <> · scheduled for {formatTime(e.scheduledFor)}</>} · started {formatTime(e.startedAt)}
            {e.completedAt && <> · finished {formatTime(e.completedAt)}</>}
            {!TERMINAL.has(e.status) && e.deadlineAt && <> · times out {formatTime(e.deadlineAt)}</>}</p>
          {e.failureReason && <p className="error">{e.failureReason}</p>}
        </div>
        <div className="row">
          {!TERMINAL.has(e.status) && (
            <button className="danger" disabled={busy} onClick={() => act(() => api.cancel(id), 'Cancelled. Running tasks finish; nothing new starts.')}>Cancel run</button>
          )}
          {isOperator && (e.status === 'FAILED' || e.status === 'TIMED_OUT') && (
            <button disabled={busy} onClick={() => act(() => api.retry(id), 'Retrying failed tasks. Succeeded tasks are kept.')}>Retry failed tasks</button>
          )}
        </div>
      </div>
      {message && <p className="notice">{message}</p>}

      <FlowDiagram execution={e} />

      {pending.length > 0 && (
        <div className="card approval stack">
          {pending.map((a) => (
            <div key={a.id} className="stack">
              <div className="row between wrap">
                <h3>Approve {a.taskKey}?</h3>
                {a.expiresAt && <span className="muted">Expires {formatTime(a.expiresAt)}</span>}
              </div>
              <Fields value={approvalInput(e, a.taskKey)} />
              <div className="row wrap">
                <input className="grow" placeholder="Comment (optional)" value={comment} onChange={(ev) => setComment(ev.target.value)} maxLength={500} />
                <button disabled={busy || Boolean(a.refusal)} onClick={() => act(() => api.approve(a.id, comment), 'Approved.')}>Approve</button>
                <button className="danger" disabled={busy} onClick={() => act(() => api.reject(a.id, comment), 'Rejected.')}>Reject</button>
              </div>
              {a.refusal && (
                <span className="row wrap">{a.refusal}.
                  {partnerCanApprove && a.requestedBy === user.id && <button className="link" disabled={busy} onClick={() => switchTo(demoPartner)}>Continue as {demoPartner}</button>}</span>
              )}
            </div>
          ))}
        </div>
      )}

      <div className="card">
        <h3>Tasks</h3>
        <table>
          <thead><tr><th>Task</th><th>Status</th><th>Attempts</th><th>Depends on</th><th>Result</th></tr></thead>
          <tbody>
            {e.tasks.map((t) => (
              <tr key={t.id}>
                <td><strong>{t.taskKey}</strong><div className="muted">{t.taskType}{t.requiresApproval ? ' · approval' : ''}</div></td>
                <td><StatusBadge status={t.status} />
                  {t.leaseOwner && <div className="muted">lease: {t.leaseOwner}</div>}
                  {t.nextAttemptAt && <div className="muted">next try {formatTime(t.nextAttemptAt)}</div>}</td>
                <td>{t.attemptCount}/{t.maxAttempts}{t.attempts.length > 0 && <AttemptList attempts={t.attempts} />}</td>
                <td>{t.dependsOn.length ? t.dependsOn.join(', ') : <span className="muted">—</span>}</td>
                <td>
                  {t.output !== null && <Json value={t.output} />}
                  {t.errorMessage && <p className="error"><code>{t.errorCategory}</code> {t.errorMessage}</p>}
                  {t.output === null && !t.errorMessage && <span className="muted">—</span>}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <div className="card">
        <h3>Timeline</h3>
        {timeline.error && <p className="error">{timeline.error}</p>}
        <ol className="timeline">
          {(timeline.data ?? []).map((entry) => <TimelineItem key={entry.id} entry={entry} />)}
        </ol>
      </div>
    </section>
  )
}

function AttemptList({ attempts }: { attempts: Attempt[] }) {
  return (
    <details>
      <summary className="muted">History</summary>
      <ol className="attempts">
        {attempts.map((a, i) => (
          <li key={i} className="muted">#{a.number} {a.outcome.replaceAll('_', ' ').toLowerCase()} · {new Date(a.startedAt).toLocaleTimeString()}
            {a.finishedAt && ` · ${((Date.parse(a.finishedAt) - Date.parse(a.startedAt)) / 1000).toFixed(2)} s`} · {a.worker}
            {a.errorCategory && <> · <code>{a.errorCategory}</code> {a.error}</>}</li>
        ))}
      </ol>
    </details>
  )
}

/** Every setting by name, so the approver reads values instead of JSON. */
function Fields({ value }: { value: Record<string, unknown> }) {
  return (
    <dl className="fields">
      {Object.entries(value).map(([name, v]) => (
        <div key={name}><dt>{name}</dt><dd>{typeof v === 'string' ? v : JSON.stringify(v)}</dd></div>
      ))}
    </dl>
  )
}

/** What the approver is agreeing to: the task's settings, with the text it takes from an earlier task filled in. */
function approvalInput(execution: Execution, taskKey: string) {
  const input = (execution.tasks.find((t) => t.taskKey === taskKey)?.input ?? {}) as Record<string, unknown>
  const source = execution.tasks.find((t) => t.taskKey === input.inputFrom)?.output as { result?: unknown } | null | undefined
  return source?.result === undefined ? input : { ...input, message: source.result }
}

function TimelineItem({ entry }: { entry: TimelineEntry }) {
  const details = entry.details ?? {}
  const taskKey = typeof details.taskKey === 'string' ? details.taskKey : null
  const actor = entry.actorType === 'USER' ? `user #${entry.actorId}` : entry.actorLabel ?? entry.actorType.toLowerCase()
  const extra = Object.entries(details).filter(([k]) => k !== 'taskKey' && k !== 'status')
  return (
    <li>
      <span className="muted">{new Date(entry.at).toLocaleTimeString()}</span>{' '}
      <strong>{entry.action.replaceAll('_', ' ').toLowerCase()}</strong>
      {taskKey && <> · <code>{taskKey}</code></>}
      <span className="muted"> · {actor}</span>
      {extra.length > 0 && <span className="muted"> · {extra.map(([k, v]) => `${k}=${String(v)}`).join(', ')}</span>}
    </li>
  )
}
