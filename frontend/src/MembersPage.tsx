import { useState, type FormEvent } from 'react'
import { api, errorText, session, type Role, type User } from './api.ts'
import { useLoad } from './hooks.ts'

const ROLES: Role[] = ['MEMBER', 'OPERATOR', 'ADMIN']

/** onChange reloads the signed-in user, whose own role or list of workspaces may have changed. */
export function MembersPage({ user, role, onChange }: { user: User; role: Role; onChange: () => Promise<void> }) {
  const members = useLoad(() => api.members(), [])
  const options = useLoad(() => api.authOptions(), [])
  const [email, setEmail] = useState('')
  const [newRole, setNewRole] = useState<Role>('MEMBER')
  const [message, setMessage] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const selfService = options.data?.selfService ?? false
  const canManage = selfService && role === 'ADMIN'

  async function act(action: () => Promise<unknown>, done: string) {
    setBusy(true)
    setMessage(null)
    try {
      await action()
      setMessage(done)
      await onChange()
    } catch (e) {
      setMessage(errorText(e))
    } finally {
      setBusy(false)
      members.reload()
    }
  }

  function add(event: FormEvent) {
    event.preventDefault()
    void act(async () => {
      await api.addMember(email, newRole)
      setEmail('')
    }, `${email} is now a member.`)
  }

  return (
    <section className="stack">
      <h2>Members</h2>
      {message && <p className="notice">{message}</p>}
      <div className="card">
        {members.error && <p className="error">{members.error}</p>}
        <div className="scroll">
          <table>
            <thead><tr><th>Name</th><th>Email</th><th>Role</th>{canManage && <th></th>}</tr></thead>
            <tbody>
              {(members.data ?? []).map((m) => (
                <tr key={m.userId}>
                  <td>{m.displayName}{m.userId === user.id && <span className="muted"> (you)</span>}</td>
                  <td>{m.email}</td>
                  <td>
                    {canManage ? (
                      <select value={m.role} disabled={busy} aria-label={`Role of ${m.email}`}
                        onChange={(e) => act(() => api.changeRole(m.userId, e.target.value as Role), `${m.email} is now ${e.target.value.toLowerCase()}.`)}>
                        {ROLES.map((r) => <option key={r} value={r}>{r.toLowerCase()}</option>)}
                      </select>
                    ) : m.role.toLowerCase()}
                  </td>
                  {canManage && <td><button className="danger" disabled={busy} onClick={() => act(() => api.removeMember(m.userId), `${m.email} was removed.`)}>Remove</button></td>}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <p className="muted">Members create and run workflows and approve other people's runs. Operators also retry failed runs. Admins also manage members.</p>
      </div>
      {canManage && (
        <form className="card stack" onSubmit={add}>
          <h3>Add a member</h3>
          <div className="row wrap form-row">
            <label>Email of an existing account<input type="email" value={email} onChange={(e) => setEmail(e.target.value)} required maxLength={254} /></label>
            <label>Role<select value={newRole} onChange={(e) => setNewRole(e.target.value as Role)}>
              {ROLES.map((r) => <option key={r} value={r}>{r.toLowerCase()}</option>)}
            </select></label>
            <button type="submit" disabled={busy}>Add</button>
          </div>
        </form>
      )}
      {selfService && <CreateWorkspace onCreated={onChange} />}
      {options.data && !selfService && <p className="muted">Members cannot be changed on this server.</p>}
    </section>
  )
}

/** Also shown alone to someone who was removed from their last workspace. */
export function CreateWorkspace({ onCreated }: { onCreated: () => Promise<void> }) {
  const [name, setName] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  async function submit(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    try {
      const created = await api.createWorkspace(name)
      session.setWorkspace(created.id)
      setName('')
      await onCreated()
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <form className="card stack" onSubmit={submit}>
      <h3>New workspace</h3>
      <div className="row wrap form-row">
        <label>Name<input value={name} onChange={(e) => setName(e.target.value)} required maxLength={100} /></label>
        <button type="submit" disabled={busy}>Create</button>
      </div>
      {error && <p className="error">{error}</p>}
    </form>
  )
}
