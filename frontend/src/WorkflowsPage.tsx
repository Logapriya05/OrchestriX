import { useState, type FormEvent } from 'react'
import { api, errorText, formatTime, type ValidationError } from './api.ts'
import { ErrorList, StatusBadge } from './common.tsx'
import { navigate, useLoad } from './hooks.ts'

const PAGE_SIZE = 50

const SAMPLE_DEFINITION = JSON.stringify({
  schemaVersion: 1,
  tasks: [
    { id: 'fetch', type: 'http.mock', params: { endpoint: 'weather', city: 'Chennai' } },
    { id: 'shout', type: 'text.transform', params: { operation: 'UPPERCASE', inputFrom: 'fetch' }, dependsOn: ['fetch'] },
    { id: 'flaky', type: 'http.mock', params: { endpoint: 'flaky' }, maxAttempts: 3 },
    { id: 'notify', type: 'notify.mock', params: { channel: 'SLACK', inputFrom: 'shout' }, dependsOn: ['shout', 'flaky'] },
  ],
}, null, 2)

export function WorkflowsPage() {
  const [page, setPage] = useState(0)
  const { data, error, loading, reload } = useLoad(() => api.workflowsPage(page, PAGE_SIZE), [page])
  const [showForm, setShowForm] = useState(false)

  return (
    <section>
      <div className="row between">
        <h2>Workflows</h2>
        <button onClick={() => setShowForm(!showForm)}>{showForm ? 'Close' : 'New workflow'}</button>
      </div>
      {showForm && <CreateWorkflowForm onCreated={(id) => { reload(); navigate(`#/workflows/${id}`) }} />}
      {loading && <p className="muted">Loading…</p>}
      {error && <p className="error">{error}</p>}
      {data && data.total === 0 && <p className="muted">No workflows yet. Create one, or ask the AI for a proposal.</p>}
      {data && data.items.length > 0 && (
        <table className="card">
          <thead><tr><th>Name</th><th>Latest version</th><th>Published</th><th>Updated</th></tr></thead>
          <tbody>
            {data.items.map((w) => (
              <tr key={w.id} className="clickable" onClick={() => navigate(`#/workflows/${w.id}`)}>
                <td><strong>{w.name}</strong>{w.description && <div className="muted">{w.description}</div>}</td>
                <td>v{w.latestVersion}</td>
                <td>{w.publishedVersion ? <StatusBadge status="PUBLISHED" /> : <span className="muted">not published</span>}
                  {w.publishedVersion && <span className="muted"> v{w.publishedVersion}</span>}</td>
                <td>{formatTime(w.updatedAt)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {data && data.total > PAGE_SIZE && (
        <div className="row between pager">
          <span className="muted">Page {page + 1} of {Math.ceil(data.total / PAGE_SIZE)} ({data.total} workflows)</span>
          <div className="row">
            <button className="secondary" disabled={page === 0} onClick={() => setPage(page - 1)}>Previous</button>
            <button className="secondary" disabled={(page + 1) * PAGE_SIZE >= data.total} onClick={() => setPage(page + 1)}>Next</button>
          </div>
        </div>
      )}
    </section>
  )
}

function CreateWorkflowForm({ onCreated }: { onCreated: (id: number) => void }) {
  const [name, setName] = useState('')
  const [description, setDescription] = useState('')
  const [definition, setDefinition] = useState(SAMPLE_DEFINITION)
  const [error, setError] = useState<string | null>(null)
  const [errors, setErrors] = useState<ValidationError[]>([])
  const [busy, setBusy] = useState(false)

  async function submit(event: FormEvent) {
    event.preventDefault()
    setError(null)
    setErrors([])
    let parsed: unknown
    try {
      parsed = JSON.parse(definition)
    } catch {
      setError('The definition is not valid JSON.')
      return
    }
    setBusy(true)
    try {
      const created = await api.createWorkflow(name, description, parsed)
      onCreated(created.id)
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <form onSubmit={submit} className="card stack">
      <label>Name<input value={name} onChange={(e) => setName(e.target.value)} required maxLength={120} /></label>
      <label>Description<input value={description} onChange={(e) => setDescription(e.target.value)} maxLength={500} /></label>
      <label>Definition (JSON)
        <textarea value={definition} onChange={(e) => setDefinition(e.target.value)} rows={16} spellCheck={false} />
      </label>
      <p className="muted">Saved as a DRAFT version. Validate and publish it on the next page before running.</p>
      {error && <p className="error">{error}</p>}
      <ErrorList errors={errors} />
      <div><button type="submit" disabled={busy}>{busy ? 'Saving…' : 'Create draft'}</button></div>
    </form>
  )
}
