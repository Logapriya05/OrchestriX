import { api, formatTime, type WorkerHealth } from './api.ts'
import { StatusBadge } from './common.tsx'
import { navigate, useLoad } from './hooks.ts'

export function AdminPage() {
  const failed = useLoad(() => api.failedExecutions(), [])
  const health = useLoad(() => api.workerHealth(), [])

  return (
    <section className="stack">
      <div className="row between">
        <h2>Operations</h2>
        <button className="secondary" onClick={() => { failed.reload(); health.reload() }}>Refresh</button>
      </div>
      <div className="card">
        <h3>Worker nodes</h3>
        {health.error && <p className="error">{health.error}</p>}
        {health.data && <WorkerNodes health={health.data} />}
      </div>
      {health.data && (
        <div className="card">
          <h3>Tasks in this workspace</h3>
          <dl className="facts">
            <div><dt>Lease duration</dt><dd>{health.data.leaseDurationMs / 1000}s</dd></div>
            <div><dt>Expired leases</dt><dd>{health.data.expiredLeases}</dd></div>
            {Object.entries(health.data.workspaceTaskCounts).map(([status, count]) => (
              <div key={status}><dt>{status.replaceAll('_', ' ').toLowerCase()} tasks</dt><dd>{count}</dd></div>
            ))}
          </dl>
        </div>
      )}
      {health.data && (
        <div className="card">
          <h3>Node that answered this page</h3>
          {health.data.localWorkerEnabled ? (
            <dl className="facts">
              <div><dt>Worker</dt><dd>{health.data.localWorkerId}</dd></div>
              <div><dt>Last poll</dt><dd>{formatTime(health.data.localLastPollAt)}</dd></div>
              <div><dt>Tasks processed</dt><dd>{health.data.localTasksProcessed}</dd></div>
              <div><dt>Running now</dt><dd>{health.data.localBusySlots} of {health.data.localConcurrency} slots</dd></div>
            </dl>
          ) : <p className="muted">API only: its worker is switched off, so it runs no tasks.</p>}
        </div>
      )}
      <div className="card">
        <h3>Failed runs</h3>
        {failed.error && <p className="error">{failed.error}</p>}
        {failed.data?.length === 0 && <p className="muted">No failed runs.</p>}
        {failed.data && failed.data.length > 0 && (
          <table>
            <thead><tr><th>Run</th><th>Workflow</th><th>Status</th><th>Reason</th><th>Finished</th></tr></thead>
            <tbody>
              {failed.data.map((r) => (
                <tr key={r.id} className="clickable" onClick={() => navigate(`#/executions/${r.id}`)}>
                  <td>#{r.id}</td><td>{r.workflowName} v{r.versionNumber}</td><td><StatusBadge status={r.status} /></td>
                  <td>{r.failureReason}</td><td>{formatTime(r.completedAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
      </div>
    </section>
  )
}

/** Every worker process, read from the database, so the list is the same whichever node answers. */
function WorkerNodes({ health }: { health: WorkerHealth }) {
  const alive = health.workers.filter((w) => w.alive)
  const held = new Map(health.leaseHolders.map((h) => [h.workerId, h.runningTasks]))
  return (
    <>
      {alive.length === 0
        ? <p className="error">No worker is alive. Tasks wait until one starts.</p>
        : <p className="muted">{alive.length} alive, {alive.reduce((sum, w) => sum + w.slots, 0)} slots in total</p>}
      {health.workers.length > 0 && (
        <table>
          <thead><tr><th>Worker</th><th>Status</th><th>Slots</th><th>Tasks held in this workspace</th><th>Last seen</th></tr></thead>
          <tbody>
            {health.workers.map((w) => (
              <tr key={w.workerId}>
                <td>{w.workerId}</td><td><StatusBadge status={w.alive ? 'ALIVE' : 'NOT_RESPONDING'} /></td>
                <td>{w.slots}</td><td>{held.get(w.workerId) ?? 0}</td><td>{formatTime(w.lastSeenAt)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  )
}
