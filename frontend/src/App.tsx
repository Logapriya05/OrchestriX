import { useEffect, useState } from 'react'
import { AdminPage } from './AdminPage.tsx'
import { api, session, setUnauthorizedHandler, type User } from './api.ts'
import logoMark from './assets/logo-mark.png'
import logoWordmark from './assets/logo-wordmark.png'
import { navigate } from './hooks.ts'
import { ExecutionPage } from './ExecutionPage.tsx'
import { LoginPage } from './LoginPage.tsx'
import { ProposalsPage } from './ProposalsPage.tsx'
import { SchedulesPage } from './SchedulesPage.tsx'
import { WorkflowDetailPage } from './WorkflowDetailPage.tsx'
import { WorkflowsPage } from './WorkflowsPage.tsx'

function useHash() {
  const [hash, setHash] = useState(window.location.hash || '#/workflows')
  useEffect(() => {
    const onChange = () => setHash(window.location.hash || '#/workflows')
    window.addEventListener('hashchange', onChange)
    return () => window.removeEventListener('hashchange', onChange)
  }, [])
  return hash
}

export default function App() {
  const [user, setUser] = useState<User | null>(null)
  const [checking, setChecking] = useState(Boolean(session.token()))
  const [workspaceId, setWorkspaceId] = useState<number | null>(session.workspace())
  const hash = useHash()

  useEffect(() => {
    setUnauthorizedHandler(() => {
      session.clear()
      setUser(null)
    })
    if (session.token()) {
      api.me().then(setUser).catch(() => session.clear()).finally(() => setChecking(false))
    }
  }, [])

  if (checking) return <p className="muted app">Loading…</p>
  if (!user) return <LoginPage onLogin={(u) => { setUser(u); setWorkspaceId(session.workspace()) }} />

  const membership = user.workspaces.find((w) => w.id === workspaceId) ?? user.workspaces[0]
  const isOperator = membership.role === 'OPERATOR' || membership.role === 'ADMIN'

  function switchWorkspace(id: number) {
    session.setWorkspace(id)
    setWorkspaceId(id)
    navigate('#/workflows')
  }

  let page
  let match
  if ((match = hash.match(/^#\/workflows\/(\d+)$/))) page = <WorkflowDetailPage key={`${membership.id}-${match[1]}`} id={Number(match[1])} />
  else if ((match = hash.match(/^#\/executions\/(\d+)$/))) page = <ExecutionPage key={`${membership.id}-${match[1]}`} id={Number(match[1])} role={membership.role} />
  else if (hash === '#/schedules') page = <SchedulesPage key={membership.id} userId={user.id} isOperator={isOperator} />
  else if (hash === '#/proposals') page = <ProposalsPage key={membership.id} />
  else if (hash === '#/admin' && isOperator) page = <AdminPage key={membership.id} />
  else page = <WorkflowsPage key={membership.id} />

  const tab = (target: string, label: string) => (
    <a href={target} className={hash.startsWith(target) ? 'active' : ''}>{label}</a>
  )

  return (
    <div className="app">
      <header>
        <h1 className="brand">
          <a href="#/workflows">
            <img className="brand-mark" src={logoMark} alt="" />
            <img className="brand-word" src={logoWordmark} alt="OrchestriX" />
          </a>
        </h1>
        <nav>
          {tab('#/workflows', 'Workflows')}
          {tab('#/schedules', 'Schedules')}
          {tab('#/proposals', 'AI proposals')}
          {isOperator && tab('#/admin', 'Operations')}
        </nav>
        <div className="row user">
          <select value={membership.id} onChange={(e) => switchWorkspace(Number(e.target.value))} aria-label="Workspace">
            {user.workspaces.map((w) => <option key={w.id} value={w.id}>{w.name} ({w.role.toLowerCase()})</option>)}
          </select>
          <span className="muted">{user.email}</span>
          <button className="secondary" onClick={() => { session.clear(); setUser(null) }}>Sign out</button>
        </div>
      </header>
      <main>{page}</main>
    </div>
  )
}
