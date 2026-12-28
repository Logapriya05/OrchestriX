import { useEffect, useState, type FormEvent } from 'react'
import { api, errorText, session, type User } from './api.ts'
import logoFull from './assets/logo-full.png'

export function LoginPage({ onLogin }: { onLogin: (user: User) => void }) {
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [busy, setBusy] = useState(false)
  const [canRegister, setCanRegister] = useState(false)
  const [demo, setDemo] = useState(false)
  const [registering, setRegistering] = useState(false)
  const [displayName, setDisplayName] = useState('')

  useEffect(() => {
    api.authOptions().then((o) => {
      setCanRegister(o.selfService)
      // The demo profile turns sign-up off. Any other server has no demo accounts by default, so do not advertise them.
      setDemo(!o.selfService)
      if (!o.selfService) setEmail((typed) => typed || 'admin@demo.local')
    }).catch(() => setCanRegister(false))
  }, [])

  async function submit(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    try {
      if (registering) await api.register(email, password, displayName)
      const result = await api.login(email, password)
      // 0 means no workspace; the app then offers to create one.
      session.save(result.token, result.user.workspaces[0]?.id ?? 0)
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
        {registering && <label>Your name<input value={displayName} onChange={(e) => setDisplayName(e.target.value)} required maxLength={80} /></label>}
        <label>Email<input type="email" value={email} onChange={(e) => setEmail(e.target.value)} required maxLength={254} /></label>
        <label>Password<input type="password" value={password} onChange={(e) => setPassword(e.target.value)} required minLength={registering ? 12 : undefined} maxLength={registering ? 72 : 200} />
          {registering && <span className="muted">At least 12 characters</span>}</label>
        {error && <p className="error">{error}</p>}
        <button type="submit" disabled={busy}>{registering ? (busy ? 'Creating…' : 'Create account') : (busy ? 'Signing in…' : 'Sign in')}</button>
        {canRegister && (
          <button type="button" className="link" onClick={() => { setRegistering(!registering); setError(null) }}>
            {registering ? 'I already have an account' : 'Create an account'}</button>
        )}
        {demo && <p className="muted">Demo accounts (password <code>orchestrix-demo</code>): admin@demo.local, member@demo.local, outsider@demo.local</p>}
      </form>
    </div>
  )
}
