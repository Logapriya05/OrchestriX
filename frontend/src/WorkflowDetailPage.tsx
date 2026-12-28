import { useState } from 'react'
import { ApiError, api, errorText, formatTime, type ValidationResult } from './api.ts'
import { ErrorList, Json, StatusBadge } from './common.tsx'
import { navigate, useLoad } from './hooks.ts'

export function WorkflowDetailPage({ id }: { id: number }) {
  const workflow = useLoad(() => api.workflow(id), [id])
  const runs = useLoad(() => api.executionsFor(id), [id])
  const [selected, setSelected] = useState<number | null>(null)
  const [message, setMessage] = useState<string | null>(null)
  const [errors, setErrors] = useState<unknown[]>([])
  const [busy, setBusy] = useState(false)
  const [editing, setEditing] = useState(false)
  const [draft, setDraft] = useState('')
  // The workflow lists its versions without their definitions; only the version on screen is loaded in full.
  const shown = selected ?? workflow.data?.versions[0]?.versionNumber
  const full = useLoad(async () => (shown === undefined ? null : api.version(id, shown)), [id, shown])

  if (workflow.loading) return <p className="muted">Loading…</p>
  if (workflow.error || !workflow.data) return <p className="error">{workflow.error}</p>
  const w = workflow.data
  const version = w.versions.find((v) => v.versionNumber === selected) ?? w.versions[0]
  // After another version is selected, the old one stays loaded until the new one arrives.
  const details = full.data?.versionNumber === version?.versionNumber ? full.data : null
  const published = w.versions.find((v) => v.status === 'PUBLISHED')

  async function act(label: string, action: () => Promise<string>) {
    setBusy(true)
    setMessage(null)
    setErrors([])
    try {
      setMessage(await action())
      workflow.reload()
      full.reload()
      runs.reload()
    } catch (e) {
      setMessage(`${label} failed: ${errorText(e)}`)
      if (e instanceof ApiError) setErrors(e.errors)
    } finally {
      setBusy(false)
    }
  }

  const validate = () => act('Validation', async () => {
    const result: ValidationResult = await api.validate(id, version!.versionNumber)
    setErrors(result.errors)
    return result.valid ? `Version ${result.versionNumber} is valid.` : `Version ${result.versionNumber} has ${result.errors.length} problem(s).`
  })
  const publish = () => act('Publish', async () => {
    const v = await api.publish(id, version!.versionNumber)
    return `Version ${v.versionNumber} is published.`
  })
  const run = () => act('Run', async () => {
    const execution = await api.startExecution(id, crypto.randomUUID())
    navigate(`#/executions/${execution.id}`)
    return 'Started.'
  })
  const saveVersion = () => act('Save', async () => {
    let parsed: unknown
    try {
      parsed = JSON.parse(draft)
    } catch {
      throw new Error('The definition is not valid JSON.')
    }
    const v = await api.addVersion(id, parsed)
    setEditing(false)
    setSelected(v.versionNumber)
    return `Saved version ${v.versionNumber} as a draft.`
  })

  return (
    <section className="stack">
      <div className="row between">
        <div>
          <button className="link" onClick={() => navigate('#/workflows')}>← Workflows</button>
          <h2>{w.name}</h2>
          {w.description && <p className="muted">{w.description}</p>}
        </div>
        <div className="row">
          <button onClick={run} disabled={busy || !published}
                  title={published ? `Runs published version ${published.versionNumber}` : 'Publish a version first'}>
            Run {published ? `v${published.versionNumber}` : ''}
          </button>
        </div>
      </div>
      {message && <p className="notice">{message}</p>}
      <ErrorList errors={errors} />

      <div className="layout">
        <div className="card">
          <h3>Versions</h3>
          <table>
            <thead><tr><th>Version</th><th>Status</th><th>Created</th></tr></thead>
            <tbody>
              {w.versions.map((v) => (
                <tr key={v.id} className={`clickable ${v.versionNumber === version?.versionNumber ? 'selected' : ''}`}
                    onClick={() => setSelected(v.versionNumber)}>
                  <td>v{v.versionNumber}</td><td><StatusBadge status={v.status} /></td><td>{formatTime(v.createdAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <h3>Recent runs</h3>
          {runs.data && runs.data.length === 0 && <p className="muted">Not run yet.</p>}
          {runs.data && runs.data.length > 0 && (
            <table>
              <thead><tr><th>Run</th><th>Version</th><th>Status</th><th>Started</th></tr></thead>
              <tbody>
                {runs.data.map((r) => (
                  <tr key={r.id} className="clickable" onClick={() => navigate(`#/executions/${r.id}`)}>
                    <td>#{r.id}</td><td>v{r.versionNumber}</td><td><StatusBadge status={r.status} /></td><td>{formatTime(r.createdAt)}{r.scheduledFor && <div className="muted">by schedule</div>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </div>

        {version && (
          <div className="card stack">
            <div className="row between">
              <h3>Version {version.versionNumber} <StatusBadge status={version.status} /></h3>
              <div className="row">
                <button className="secondary" onClick={validate} disabled={busy}>Validate</button>
                <button onClick={publish} disabled={busy || version.status === 'PUBLISHED' || version.status === 'ARCHIVED'}>Publish</button>
              </div>
            </div>
            {details?.validationErrors && <ErrorList errors={details.validationErrors} />}
            {!details && (full.error ? <p className="error">{full.error}</p> : <p className="muted">Loading…</p>)}
            {!editing && details && <Json value={details.definition} />}
            {!editing && details && (
              <div><button className="secondary" onClick={() => { setDraft(JSON.stringify(details.definition, null, 2)); setEditing(true) }}>
                Edit as new version</button></div>
            )}
            {editing && (
              <>
                <p className="muted">Versions are immutable. Saving creates version {w.versions[0].versionNumber + 1} as a draft; runs already started keep their version.</p>
                <textarea value={draft} onChange={(e) => setDraft(e.target.value)} rows={16} spellCheck={false} />
                <div className="row">
                  <button onClick={saveVersion} disabled={busy}>Save new version</button>
                  <button className="secondary" onClick={() => setEditing(false)}>Cancel</button>
                </div>
              </>
            )}
          </div>
        )}
      </div>
    </section>
  )
}
