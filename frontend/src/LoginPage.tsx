import { useState, type FormEvent } from 'react'
import { api, errorText, session, type User } from './api.ts'
import logoFull from './assets/logo-full.png'

export function LoginPage({ onLogin }: { onLogin: (user: User) => void }) {
  const [email, setEmail] = useState('admin@demo.local')
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)

  async function submit(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    try {
      const result = await api.login(email, password)
      const first = result.user.workspaces[0]
      if (!first) {
        setError('This account is not a member of any workspace.')
        return
      }
      session.save(result.token, first.id)
      onLogin(result.user)
    } catch (e) {
      setError(errorText(e))
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="login">
      <h1 className="login-logo"><img src={logoFull} alt="OrchestriX: Backend Infrastructure & Workflow Orchestration" /></h1>
      <p className="muted">Durable workflow engine. AI proposes, people approve, the engine executes.</p>
      <form onSubmit={submit} className="card stack">
        <label>Email<input type="email" value={email} onChange={(e) => setEmail(e.target.value)} required maxLength={254} /></label>
        <label>Password<input type="password" value={password} onChange={(e) => setPassword(e.target.value)} required maxLength={200} /></label>
        {error && <p className="error">{error}</p>}
        <button type="submit" disabled={busy}>{busy ? 'Signing in…' : 'Sign in'}</button>
        <p className="muted">Demo accounts (password <code>orchestrix-demo</code>): admin@demo.local, member@demo.local, outsider@demo.local</p>
      </form>
    </div>
  )
}
