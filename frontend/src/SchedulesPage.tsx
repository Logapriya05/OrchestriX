import { useState, type FormEvent } from 'react'
import { api, errorText, formatTime, type Schedule } from './api.ts'
import { useLoad } from './hooks.ts'

const EXAMPLES = [
  { cron: '0 9 * * 1-5', label: 'Weekdays at 09:00' },
  { cron: '0 * * * *', label: 'Every hour' },
  { cron: '*/5 * * * *', label: 'Every 5 minutes' },
]

export function SchedulesPage({ userId, isOperator }: { userId: number; isOperator: boolean }) {
  const schedules = useLoad(() => api.schedules(), [])
  const [message, setMessage] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  async function act(action: () => Promise<unknown>, done: string) {
    setBusy(true)
    setMessage(null)
    try {
      await action()
      setMessage(done)
    } catch (e) {
      setMessage(errorText(e))
    } finally {
      setBusy(false)
      schedules.reload()
    }
  }

  const remove = (s: Schedule) => {
    if (window.confirm(`Delete the schedule for "${s.workflowName}"? Its past runs are kept.`)) {
      act(() => api.deleteSchedule(s.id), 'Schedule deleted.')
    }
  }

  return (
    <section className="stack">
      <div className="row between">
        <h2>Schedules</h2>
        <button className="secondary" onClick={schedules.reload}>Refresh</button>
      </div>
      <CreateScheduleForm busy={busy} onCreate={(workflowId, cron, timezone) =>
        act(() => api.createSchedule(workflowId, cron, timezone), 'Schedule created.')} />
      {message && <p className="notice" role="status">{message}</p>}
      {schedules.loading && <p className="muted">Loading…</p>}
      {schedules.error && <p className="error">{schedules.error}</p>}
      {schedules.data?.length === 0 && <p className="muted">No schedules yet.</p>}
      {schedules.data && schedules.data.length > 0 && (
        <div className="card scroll">
          <table>
            <thead><tr><th>Workflow</th><th>Cron</th><th>Next run</th><th>Last run</th><th></th></tr></thead>
            <tbody>
              {schedules.data.map((s) => (
                <tr key={s.id}>
                  <td><a href={`#/workflows/${s.workflowId}`}>{s.workflowName}</a></td>
                  <td><code>{s.cron}</code><div className="muted">{s.timezone}</div></td>
                  <td>{s.enabled ? formatTime(s.nextFireAt) : <span className="pill muted">off</span>}</td>
                  <td>{formatTime(s.lastFiredAt)}{s.lastError && <div className="error">Last attempt failed: {s.lastError}</div>}</td>
                  <td>
                    {(isOperator || s.createdBy === userId) && (
                      <div className="row">
                        <button className="secondary" disabled={busy}
                                onClick={() => act(() => api.setScheduleEnabled(s.id, !s.enabled), s.enabled ? 'Schedule turned off.' : 'Schedule turned on.')}>
                          {s.enabled ? 'Turn off' : 'Turn on'}
                        </button>
                        <button className="danger" disabled={busy} onClick={() => remove(s)}>Delete</button>
                      </div>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  )
}

function CreateScheduleForm({ busy, onCreate }: { busy: boolean; onCreate: (workflowId: number, cron: string, timezone: string) => void }) {
  const workflows = useLoad(() => api.workflows(), [])
  const [workflowId, setWorkflowId] = useState('')
  const [cron, setCron] = useState(EXAMPLES[0].cron)
  const [timezone, setTimezone] = useState(Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC')
  const published = (workflows.data ?? []).filter((w) => w.publishedVersion)

  function submit(event: FormEvent) {
    event.preventDefault()
    onCreate(Number(workflowId), cron, timezone)
  }

  if (workflows.error) return <p className="error">{workflows.error}</p>
  if (workflows.data && published.length === 0) return <p className="muted">Publish a workflow first, then you can schedule it here.</p>
  return (
    <form className="card stack" onSubmit={submit}>
      <div className="row wrap form-row">
        <label>Workflow
          <select value={workflowId} onChange={(e) => setWorkflowId(e.target.value)} required>
            <option value="">Choose…</option>
            {published.map((w) => <option key={w.id} value={w.id}>{w.name}</option>)}
          </select>
        </label>
        <label>Cron (minute hour day month weekday)
          <input value={cron} onChange={(e) => setCron(e.target.value)} required maxLength={100} spellCheck={false} />
        </label>
        <label>Time zone
          <input value={timezone} onChange={(e) => setTimezone(e.target.value)} required maxLength={64} spellCheck={false} />
        </label>
        <button disabled={busy}>Add schedule</button>
      </div>
      <div className="row wrap">
        {EXAMPLES.map((x) => <button type="button" key={x.cron} className="chip" onClick={() => setCron(x.cron)}>{x.label}</button>)}
      </div>
      <p className="muted">Each run uses the version that is published at that moment.</p>
    </form>
  )
}
