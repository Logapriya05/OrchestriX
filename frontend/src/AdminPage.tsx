import { api, formatTime } from './api.ts'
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
        <h3>Worker health</h3>
        {health.error && <p className="error">{health.error}</p>}
        {health.data && (
          <dl className="facts">
            <div><dt>This node's worker</dt><dd>{health.data.localWorkerId} {health.data.localWorkerEnabled ? '' : '(disabled)'}</dd></div>
            <div><dt>Last poll</dt><dd>{formatTime(health.data.localLastPollAt)}</dd></div>
            <div><dt>Tasks processed</dt><dd>{health.data.localTasksProcessed}</dd></div>
            <div><dt>Running now</dt><dd>{health.data.localBusySlots} of {health.data.localConcurrency} slots</dd></div>
            <div><dt>Lease duration</dt><dd>{health.data.leaseDurationMs / 1000}s</dd></div>
            <div><dt>Expired leases</dt><dd>{health.data.expiredLeases}</dd></div>
            {Object.entries(health.data.workspaceTaskCounts).map(([status, count]) => (
              <div key={status}><dt>{status.replaceAll('_', ' ').toLowerCase()} tasks</dt><dd>{count}</dd></div>
            ))}
          </dl>
        )}
      </div>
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
