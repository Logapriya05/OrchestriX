#!/usr/bin/env node
// Reliability test: several OrchestriX processes under steady load while things are broken on purpose.
//
//   node scripts/reliability-test.mjs endurance --jar new.jar --minutes 120
//   node scripts/reliability-test.mjs upgrade   --jar new.jar --old-jar old.jar
//
// Needs Docker, JDK 21 and Node 22. It starts its own PostgreSQL and Prometheus containers, one API process, three worker
// processes and a local stand-in for the AI and the email provider. Nothing leaves this computer, and no other database is
// touched. Targets and definitions: docs/operations-targets.md. Results go to --out (default: a new folder in the temp folder).

import { execFileSync, spawn } from 'node:child_process'
import { randomBytes, randomUUID } from 'node:crypto'
import { appendFileSync, copyFileSync, createWriteStream, mkdirSync, mkdtempSync, readFileSync, writeFileSync } from 'node:fs'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'

const { values: opt, positionals } = parseArgs({
  allowPositionals: true,
  options: {
    jar: { type: 'string' },
    'old-jar': { type: 'string' },
    minutes: { type: 'string', default: '120' },
    rate: { type: 'string', default: '300' }, // standard runs per minute
    out: { type: 'string' },
  },
})
const scenario = positionals[0]
if (!['endurance', 'upgrade'].includes(scenario) || !opt.jar || (scenario === 'upgrade' && !opt['old-jar'])) {
  console.error('Usage: reliability-test.mjs endurance|upgrade --jar FILE [--old-jar FILE] [--minutes 120] [--rate 300] [--out DIR]')
  process.exit(2)
}

const root = join(dirname(fileURLToPath(import.meta.url)), '..')
const out = opt.out ? resolve(opt.out) : mkdtempSync(join(tmpdir(), 'orchestrix-reliability-'))
mkdirSync(out, { recursive: true })
const PG = 'orchestrix-reliability-db'
const PROM = 'orchestrix-reliability-prometheus'
const PG_PORT = 55432
const PROM_PORT = 59090
const STUB_PORT = 18099
const API_PORT = 18080
const DB_PASSWORD = randomBytes(12).toString('hex')
const JWT_SECRET = randomBytes(32).toString('hex')
const LEASE_MS = 30000 // the default

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const now = () => new Date().toISOString()
const docker = (...args) => execFileSync('docker', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], maxBuffer: 1 << 28 }).trim()
function event(name, data = {}) {
  const line = { at: now(), event: name, ...data }
  appendFileSync(join(out, 'events.jsonl'), JSON.stringify(line) + '\n')
  console.log(JSON.stringify(line))
}
/** One JSON value from PostgreSQL. */
function sql(query) {
  const text = docker('exec', PG, 'psql', '-U', 'orchestrix', '-d', 'orchestrix', '-At', '-v', 'ON_ERROR_STOP=1', '-c', query)
  return text === '' ? null : JSON.parse(text)
}
const rows = (query) => sql(`SELECT coalesce(json_agg(q), '[]') FROM (${query}) q`)
const percentile = (sorted, p) => sorted[Math.max(0, Math.ceil((p / 100) * sorted.length) - 1)]

// --- stand-in for Anthropic and Resend ----------------------------------------------------------------------------------

const stub = { aiDelay: 200, mailDelay: 100, aiRequests: 0, mailRequests: 0, mails: new Map() }
const PROPOSAL = JSON.stringify({
  name: 'stand-in answer',
  workflow: { schemaVersion: 1, tasks: [{ id: 'a', type: 'text.transform', params: { operation: 'TRIM', text: 'x' } }] },
})
const stubServer = createServer((req, res) => {
  const chunks = []
  req.on('data', (c) => chunks.push(c)).on('end', async () => {
    const reply = (status, body) => {
      res.writeHead(status, { 'Content-Type': 'application/json' })
      res.end(JSON.stringify(body))
    }
    if (req.url.startsWith('/v1/messages')) {
      stub.aiRequests++
      await sleep(stub.aiDelay)
      reply(200, {
        id: 'msg_standin', type: 'message', role: 'assistant', model: 'stand-in', stop_reason: 'end_turn', stop_sequence: null,
        content: [{ type: 'text', text: PROPOSAL }], usage: { input_tokens: 1000, output_tokens: 100 },
      })
    } else if (req.url === '/emails') {
      stub.mailRequests++
      // Like Resend: a key seen before is not a second email, also when nobody waited for the first answer.
      const key = req.headers['idempotency-key']
      if (!stub.mails.has(key)) stub.mails.set(key, randomUUID())
      await sleep(stub.mailDelay)
      reply(200, { id: stub.mails.get(key) })
    } else reply(404, {})
  })
})

// --- processes ------------------------------------------------------------------------------------------------------------

const nodes = new Map() // name -> { name, port, child, jar }
function startNode(name, jar, extraEnv = {}) {
  const index = ['api', 'worker-1', 'worker-2', 'worker-3'].indexOf(name)
  const env = { ...process.env }
  delete env.JAVA_TOOL_OPTIONS // proxy settings of this shell; everything here is local
  const child = spawn('java', [`-Xmx${name === 'api' ? 384 : 256}m`, '-jar', jar], {
    env: {
      ...env,
      ORCHESTRIX_SERVER_PORT: String(API_PORT + index),
      ORCHESTRIX_DB_URL: `jdbc:postgresql://localhost:${PG_PORT}/orchestrix`,
      ORCHESTRIX_DB_PASSWORD: DB_PASSWORD,
      ORCHESTRIX_FLYWAY_LOCATIONS: 'classpath:db/migration,classpath:db/seed',
      ORCHESTRIX_JWT_SECRET: JWT_SECRET,
      ORCHESTRIX_WORKER_ENABLED: String(name !== 'api'),
      ORCHESTRIX_WAIT_TOOL_ENABLED: 'true',
      ORCHESTRIX_AI_PROVIDER: 'anthropic',
      ORCHESTRIX_AI_DAILY_BUDGET_USD: '1000',
      ANTHROPIC_BASE_URL: `http://localhost:${STUB_PORT}`,
      ANTHROPIC_API_KEY: 'stand-in',
      ORCHESTRIX_EMAIL_ENABLED: 'true',
      ORCHESTRIX_EMAIL_ALLOWED_RECIPIENTS: 'person@example.com',
      ORCHESTRIX_EMAIL_BASEURL: `http://localhost:${STUB_PORT}`,
      RESEND_API_KEY: 'stand-in',
      ...extraEnv,
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  })
  const log = createWriteStream(join(out, `${name}.log`), { flags: 'a' })
  child.stdout.pipe(log)
  child.stderr.pipe(log)
  const node = { name, port: API_PORT + index, child, jar, workerId: null }
  child.on('exit', (code, signal) => event('process-exit', { name, code, signal }))
  nodes.set(name, node)
  return node
}
async function ready(node, timeoutMs = 120000) {
  const start = Date.now()
  while (Date.now() - start < timeoutMs) {
    try {
      const r = await fetch(`http://localhost:${node.port}/actuator/health/readiness`, { signal: AbortSignal.timeout(3000) })
      if (r.ok) return (Date.now() - start) / 1000
    } catch { /* not up yet */ }
    if (node.child.exitCode !== null) break
    await sleep(250)
  }
  throw new Error(`${node.name} did not become ready, see ${out}/${node.name}.log`)
}
const exited = (node) => new Promise((r) => (node.child.exitCode !== null || node.child.signalCode ? r() : node.child.once('exit', r)))

async function startInfrastructure() {
  for (const name of [PG, PROM]) { try { docker('rm', '-f', '-v', name) } catch { /* not there */ } }
  docker('run', '-d', '--name', PG, '-p', `127.0.0.1:${PG_PORT}:5432`, '-e', 'POSTGRES_USER=orchestrix', '-e', 'POSTGRES_DB=orchestrix',
    '-e', `POSTGRES_PASSWORD=${DB_PASSWORD}`, 'postgres:16-alpine')
  await databaseReady()
  // The rules from the repository, with one target per process.
  copyFileSync(join(root, 'observability', 'alerts.yml'), join(out, 'alerts.yml'))
  const targets = [0, 1, 2, 3].map((i) => `"localhost:${API_PORT + i}"`).join(', ')
  writeFileSync(join(out, 'prometheus.yml'), readFileSync(join(root, 'observability', 'prometheus.yml'), 'utf8')
    .replace('["host.docker.internal:8080"]', `[${targets}]`))
  docker('run', '-d', '--name', PROM, '--network', 'host', '-v', `${out}/prometheus.yml:/etc/prometheus/prometheus.yml:ro`,
    '-v', `${out}/alerts.yml:/etc/prometheus/alerts.yml:ro`, 'prom/prometheus:v3.5.0', '--config.file=/etc/prometheus/prometheus.yml',
    `--web.listen-address=127.0.0.1:${PROM_PORT}`)
  await new Promise((r) => stubServer.listen(STUB_PORT, '127.0.0.1', r))
}
/** Real queries over TCP: during its first start the image also runs a temporary server without TCP. */
async function databaseReady() {
  for (;;) {
    try {
      docker('exec', PG, 'psql', '-h', '127.0.0.1', '-U', 'orchestrix', '-d', 'orchestrix', '-c', 'SELECT 1')
      return Date.now()
    } catch { await sleep(200) }
  }
}

// --- client -----------------------------------------------------------------------------------------------------------------

const tokens = {}
const signingIn = {}
const api = { requests: 0, serverErrors: 0, noAnswer: 0, byMinute: {} }
async function call(method, path, body, { as = 'member', headers = {}, timeout = 60000 } = {}) {
  api.requests++
  const minute = now().slice(0, 16)
  const slot = (api.byMinute[minute] ??= { requests: 0, serverErrors: 0, noAnswer: 0 })
  slot.requests++
  let response
  try {
    response = await fetch(`http://localhost:${API_PORT}${path}`, {
      method,
      signal: AbortSignal.timeout(timeout),
      headers: { 'Content-Type': 'application/json', 'X-Workspace-Id': '1', ...(tokens[as] && { Authorization: `Bearer ${tokens[as]}` }), ...headers },
      body: body && JSON.stringify(body),
    })
  } catch (e) {
    api.noAnswer++
    slot.noAnswer++
    throw e
  }
  if (response.status >= 500) { api.serverErrors++; slot.serverErrors++ }
  // A version with sessions refuses the tokens of a version without them (ADR-052), like a page that sends the user to the sign-in.
  if (response.status === 401 && !path.endsWith('/login')) {
    api.signInsAfterAnUpdate = (api.signInsAfterAnUpdate ?? 0) + 1
    await (signingIn[as] ??= login(as).finally(() => { delete signingIn[as] }))
    return call(method, path, body, { as, headers, timeout })
  }
  const text = await response.text()
  if (!response.ok) throw Object.assign(new Error(`${method} ${path} -> ${response.status} ${text.slice(0, 200)}`), { status: response.status })
  return text ? JSON.parse(text) : null
}
const login = async (as) => {
  tokens[as] = (await call('POST', '/api/v1/auth/login', { email: `${as}@demo.local`, password: 'orchestrix-demo' })).token
}
const accepted = new Map() // idempotency key -> { id, kind }
const start = { attempts: 0, needingRetry: 0, slowestMs: 0 }
/** What a careful client does: the same key again until it gets an answer. */
async function startRun(kind, workflowId) {
  const key = randomUUID()
  const begin = Date.now()
  for (let attempt = 1; ; attempt++) {
    start.attempts++
    try {
      const run = await call('POST', `/api/v1/workflows/${workflowId}/executions`, undefined, { headers: { 'Idempotency-Key': key } })
      accepted.set(key, { id: run.id, kind })
      start.slowestMs = Math.max(start.slowestMs, Date.now() - begin)
      return run.id
    } catch (e) {
      if (e.status && e.status < 500 && e.status !== 409 && e.status !== 429) throw e
      if (attempt === 1) start.needingRetry++
      await sleep(1000)
    }
  }
}

/** A second account approves: nobody can approve a run they started. Tries again while the API is away. */
async function approve(runId) {
  for (;;) {
    try {
      const run = await call('GET', `/api/v1/executions/${runId}`, undefined, { as: 'admin' })
      if (!['RUNNING', 'WAITING_FOR_APPROVAL', 'PENDING'].includes(run.status) || run.approvals.some((a) => a.status === 'APPROVED')) return
      const open = run.approvals.find((a) => a.status === 'PENDING')
      if (open) await call('POST', `/api/v1/approvals/${open.id}/approve`, {}, { as: 'admin' })
    } catch (e) {
      if (e.status && e.status < 500 && e.status !== 409) throw e
    }
    await sleep(1000)
  }
}

const task = (id, type, params, dependsOn) => ({ id, type, params, ...(dependsOn && { dependsOn }) })
const DEFINITIONS = {
  standard: [
    task('a', 'http.mock', { endpoint: 'weather', city: 'Chennai' }),
    task('b', 'text.transform', { operation: 'UPPERCASE', inputFrom: 'a' }, ['a']),
    task('c', 'http.mock', { endpoint: 'exchange-rate', from: 'USD', to: 'INR' }, ['a']),
    task('d', 'text.transform', { operation: 'UPPERCASE', inputFrom: 'b' }, ['b', 'c']),
  ],
  // Long enough to be in progress when something breaks.
  slow: [
    task('a', 'demo.wait', { seconds: 4, text: 'one' }),
    task('b', 'demo.wait', { seconds: 4, inputFrom: 'a' }, ['a']),
  ],
  email: [
    task('a', 'text.transform', { operation: 'TRIM', text: 'hello' }),
    { ...task('b', 'email.send', { to: 'person@example.com', subject: 'Test', inputFrom: 'a' }, ['a']), maxAttempts: 5 },
  ],
}
const workflowIds = {}
async function createWorkflows() {
  await login('admin')
  await login('member')
  for (const [kind, tasks] of Object.entries(DEFINITIONS)) {
    const wf = await call('POST', '/api/v1/workflows', { name: `reliability ${kind}`, definition: { schemaVersion: 1, tasks } })
    await call('POST', `/api/v1/workflows/${wf.id}/publish`)
    workflowIds[kind] = wf.id
  }
  const scheduled = await call('POST', '/api/v1/workflows', { name: 'reliability schedule', definition: { schemaVersion: 1, tasks: DEFINITIONS.standard } })
  await call('POST', `/api/v1/workflows/${scheduled.id}/publish`)
  await call('POST', '/api/v1/schedules', { workflowId: scheduled.id, cron: '* * * * *', timezone: 'UTC' })
  workflowIds.schedule = scheduled.id
}

const pendingWork = new Set()
let loading = true
/** Open loop: starts follow the clock and do not wait for earlier ones. */
function every(perMinute, fn) {
  const begin = performance.now()
  return (async () => {
    for (let i = 0; loading; i++) {
      const wait = begin + (i * 60000) / perMinute - performance.now()
      if (wait > 0) await sleep(wait)
      if (!loading) return
      const p = fn().catch((e) => event('client-error', { message: String(e.message).slice(0, 300) }))
      pendingWork.add(p)
      p.finally(() => pendingWork.delete(p))
    }
  })()
}
const proposals = {}
function startLoad() {
  return [
    every(Number(opt.rate), () => startRun('standard', workflowIds.standard)),
    every(30, () => startRun('slow', workflowIds.slow)),
    every(6, async () => approve(await startRun('email', workflowIds.email))),
    every(6, async () => {
      const p = await call('POST', '/api/v1/workflow-proposals', { goal: 'trim a text' })
      const result = p.errorCategory ?? p.status
      proposals[result] = (proposals[result] ?? 0) + 1
    }),
  ]
}

// --- measuring --------------------------------------------------------------------------------------------------------------

const metric = (text, name) => [...text.matchAll(new RegExp(`^${name}(?:\\{[^}]*\\})? (\\S+)$`, 'gm'))].reduce((s, m) => s + Number(m[1]), 0)
async function sample() {
  const line = { at: now(), nodes: {} }
  for (const node of nodes.values()) {
    if (node.child.exitCode !== null || node.child.signalCode) continue
    try {
      const text = await (await fetch(`http://localhost:${node.port}/actuator/prometheus`, { signal: AbortSignal.timeout(5000) })).text()
      const status = readFileSync(`/proc/${node.child.pid}/status`, 'utf8')
      line.nodes[node.name] = {
        pid: node.child.pid,
        rssMb: Math.round(Number(/VmRSS:\s+(\d+)/.exec(status)[1]) / 1024),
        // Rises until the next collection. Compare the lowest value of longer periods, not single samples.
        heapUsedMb: Math.round([...text.matchAll(/^jvm_memory_used_bytes\{[^}]*area="heap"[^}]*\} (\S+)$/gm)].reduce((s, m) => s + Number(m[1]), 0) / 1048576),
        threads: metric(text, 'jvm_threads_live_threads'),
        dbActive: metric(text, 'hikaricp_connections_active'),
        dbConnections: metric(text, 'hikaricp_connections'),
        files: metric(text, 'process_files_open_files'),
      }
    } catch { line.nodes[node.name] = null }
  }
  try {
    line.postgresConnections = sql("SELECT count(*) FROM pg_stat_activity WHERE datname = 'orchestrix' AND backend_type = 'client backend'")
    line.databaseMb = sql("SELECT pg_database_size('orchestrix') / 1048576")
  } catch { line.postgresConnections = null }
  appendFileSync(join(out, 'samples.jsonl'), JSON.stringify(line) + '\n')
}
const firing = new Map()
const alerts = []
async function watchAlerts() {
  try {
    const { data } = await (await fetch(`http://127.0.0.1:${PROM_PORT}/api/v1/alerts`, { signal: AbortSignal.timeout(3000) })).json()
    const current = new Set()
    for (const a of data.alerts.filter((x) => x.state === 'firing')) {
      const name = a.labels.alertname + (a.labels.instance ? ` ${a.labels.instance}` : '')
      current.add(name)
      if (!firing.has(name)) {
        const entry = { name, from: now(), to: null }
        firing.set(name, entry)
        alerts.push(entry)
        event('alert-firing', { name, summary: a.annotations.summary })
      }
    }
    for (const [name, entry] of firing) {
      if (!current.has(name)) { entry.to = now(); firing.delete(name); event('alert-cleared', { name }) }
    }
  } catch { /* Prometheus is starting */ }
}
/** What the database says at this moment. */
const counts = () => rows(`SELECT 'run ' || status AS what, count(*) FROM workflow_executions GROUP BY 1
  UNION ALL SELECT 'task ' || status, count(*) FROM task_executions GROUP BY 1 ORDER BY 1`).reduce((o, r) => ({ ...o, [r.what]: r.count }), {})
const runningTasks = (where = 'true') => rows(`SELECT t.id, t.task_key, t.task_type, t.attempt_count, t.max_attempts, t.lease_owner, t.lease_expires_at
  FROM task_executions t WHERE t.status = 'RUNNING' AND ${where}`)
const nextStart = (taskId, afterAttempt) => sql(`SELECT to_json(min(created_at)) FROM audit_events WHERE action = 'TASK_STARTED'
  AND resource_type = 'TASK' AND resource_id = ${taskId} AND (metadata->>'attempt')::int > ${afterAttempt}`)

const faults = []
async function fault(name, action) {
  const record = { name, before: safely(counts), requestsBefore: { ...api, byMinute: undefined }, start: now() }
  event('fault-start', { name })
  Object.assign(record, await action(record))
  record.requestsAfter = { ...api, byMinute: undefined }
  record.after = safely(counts)
  faults.push(record)
  event('fault-done', { name, ...Object.fromEntries(Object.entries(record).filter(([k]) => !['name', 'before', 'after', 'requestsBefore', 'requestsAfter'].includes(k))) })
}
const safely = (fn) => { try { return fn() } catch { return null } }

async function killWorker() {
  // Kill the worker that holds the most slow tasks, so that something is really interrupted.
  let victim
  let interrupted = []
  while (interrupted.length === 0) {
    const owners = {}
    for (const t of runningTasks("t.task_type = 'demo.wait' AND t.started_at > now() - interval '2 seconds'")) {
      const id = t.lease_owner.split('#')[0]
      owners[id] = (owners[id] ?? 0) + 1
    }
    const [id] = Object.entries(owners).sort((a, b) => b[1] - a[1])[0] ?? []
    victim = [...nodes.values()].find((n) => n.workerId === id)
    if (!victim) { await sleep(200); continue }
    victim.child.kill('SIGKILL')
    await exited(victim)
    var killedAt = Date.now()
    interrupted = runningTasks(`t.lease_owner LIKE '${id}#%'`)
  }
  const tasks = []
  for (const t of interrupted) {
    let startedAgain = null
    for (let i = 0; i < 240 && !startedAgain; i++) {
      startedAgain = nextStart(t.id, t.attempt_count)
      if (!startedAgain) await sleep(500)
    }
    tasks.push({ task: t.id, type: t.task_type, attempt: t.attempt_count, eligible: t.attempt_count < t.max_attempts,
      secondsUntilStartedAgain: startedAgain && (Date.parse(startedAgain) - killedAt) / 1000 })
  }
  await sleep(60000)
  await startWorker(victim.name, victim.jar)
  return { victim: victim.name, killedAt: new Date(killedAt).toISOString(), workerBackAt: now(), tasks }
}
async function stopDatabase(seconds) {
  const interrupted = runningTasks()
  docker('kill', PG)
  const downAt = Date.now()
  await sleep(seconds * 1000)
  docker('start', PG)
  const upAt = await databaseReady()
  const since = new Date(upAt).toISOString()
  let first
  while (!(first = sql(`SELECT to_json(min(created_at)) FROM audit_events WHERE action = 'TASK_STARTED' AND created_at > '${since}'`))) await sleep(200)
  let apiAt
  while (!apiAt) { try { await call('GET', '/api/v1/workflows?size=1'); apiAt = Date.now() } catch { await sleep(500) } }
  return { databaseDownAt: new Date(downAt).toISOString(), databaseUpAt: since, tasksRunningAtTheStop: interrupted.length,
    secondsUntilAWorkerStartsATask: (Date.parse(first) - upAt) / 1000, secondsUntilTheApiAnswers: (apiAt - upAt) / 1000 }
}
async function slowService(field, delayMs, ms) {
  const normal = stub[field]
  const requests = { ai: stub.aiRequests, mail: stub.mailRequests }
  const outcomes = { ...proposals }
  stub[field] = delayMs
  await sleep(ms)
  stub[field] = normal
  const over = Date.now()
  return { delayMs, slowUntil: new Date(over).toISOString(), aiRequests: stub.aiRequests - requests.ai, emailRequests: stub.mailRequests - requests.mail,
    proposalResults: Object.fromEntries(Object.entries(proposals).map(([k, v]) => [k, v - (outcomes[k] ?? 0)]).filter(([, v]) => v)) }
}

/** What the runbook tells an operator to do when the service works again. The provider must not see one new email. */
async function retryFailedEmails() {
  await sleep(60000) // attempts that are still in progress end first
  const failed = rows(`SELECT id FROM workflow_executions WHERE workflow_id = ${workflowIds.email} AND status = 'FAILED'`).map((r) => r.id)
  const mailsBefore = new Set(stub.mails.keys())
  const keys = () => sql(`SELECT coalesce(json_agg(d.provider_key), '[]') FROM email_deliveries d JOIN task_executions t ON t.id = d.task_execution_id
    WHERE t.execution_id IN (${failed.join(',') || 0})`)
  const keysBefore = keys()
  const states = await Promise.all(failed.map(async (id) => {
    await call('POST', `/api/v1/executions/${id}/retry`, undefined, { as: 'admin' })
    for (let i = 0; i < 60; i++) {
      const run = await call('GET', `/api/v1/executions/${id}`, undefined, { as: 'admin' })
      const open = run.approvals.find((a) => a.status === 'PENDING')
      if (open) await call('POST', `/api/v1/approvals/${open.id}/approve`, {}, { as: 'admin' })
      else if (['COMPLETED', 'FAILED'].includes(run.status)) return run.status
      await sleep(1000)
    }
    return 'NOT FINISHED'
  }))
  return {
    failedRuns: failed.length,
    alreadyReceivedByTheProvider: keysBefore.filter((k) => mailsBefore.has(k)).length,
    afterTheRetry: states.reduce((o, st) => ({ ...o, [st]: (o[st] ?? 0) + 1 }), {}),
    keysChangedByTheRetry: keys().filter((k) => !keysBefore.includes(k)).length,
  }
}

/** A new worker is the one row that was not there before. */
async function startWorker(name, jar, env) {
  const known = new Set(rows('SELECT worker_id FROM worker_nodes').map((r) => r.worker_id))
  const node = startNode(name, jar, env)
  await ready(node)
  while (!node.workerId) {
    node.workerId = rows('SELECT worker_id FROM worker_nodes').map((r) => r.worker_id).find((id) => !known.has(id)) ?? null
    if (!node.workerId) await sleep(200)
  }
  return node
}

/** Wait until every accepted run has an end, then check the whole history. */
async function verify(windows) {
  loading = false
  await Promise.all([...pendingWork])
  // Only this process knows these. Saved first, so that a mistake in a check below cannot lose them.
  writeFileSync(join(out, 'client.json'), JSON.stringify({ windows, faults, alerts, api, start, proposals, aiRequests: stub.aiRequests,
    mailRequests: stub.mailRequests, mails: [...stub.mails], accepted: [...accepted] }))
  sql(`WITH x AS (UPDATE workflow_schedules SET enabled = false RETURNING 1) SELECT count(*) FROM x`)
  const drainStart = Date.now()
  while (Date.now() - drainStart < 300000) {
    const open = sql("SELECT count(*) FROM workflow_executions WHERE status IN ('PENDING', 'RUNNING', 'WAITING_FOR_APPROVAL')")
    if (open === 0) break
    await sleep(1000)
  }
  const known = new Map(rows('SELECT id, status FROM workflow_executions').map((r) => [r.id, r.status]))
  const ids = [...accepted.values()].map((a) => a.id)
  const quantiles = (list) => ({ n: list.length, p50: percentile(list, 50), p95: percentile(list, 95), p99: percentile(list, 99), max: list.at(-1) })
  const sorted = (query) => rows(query).map((r) => Number(r.v)).sort((a, b) => a - b)
  const inWindow = ([from, to]) => `e.created_at >= '${from}' AND e.created_at < '${to}'`
  const startDelays = (w) => sorted(`SELECT extract(epoch FROM min(t.started_at) - e.created_at) AS v FROM workflow_executions e JOIN task_executions t
    ON t.execution_id = e.id WHERE ${inWindow(w)} GROUP BY e.id`)
  const durations = (w) => sorted(`SELECT extract(epoch FROM e.completed_at - e.created_at) AS v FROM workflow_executions e
    WHERE e.workflow_id = ${workflowIds.standard} AND e.status = 'COMPLETED' AND ${inWindow(w)}`)
  const byWindow = Object.fromEntries(Object.entries(windows).map(([name, w]) => {
    const d = startDelays(w)
    return [name, { from: w[0], to: w[1], startDelaySeconds: quantiles(d), startedWithin5s: d.filter((x) => x <= 5).length / d.length, standardRunSeconds: quantiles(durations(w)) }]
  }))
  return {
    acceptedByTheApi: ids.length,
    acceptedTwiceForOneKey: ids.length - new Set(ids).size,
    acceptedButMissing: ids.filter((id) => !known.has(id)).length,
    notFinished: [...known.values()].filter((s) => ['PENDING', 'RUNNING', 'WAITING_FOR_APPROVAL'].includes(s)).length,
    runsNobodyWasToldAbout: known.size - ids.length - sql('SELECT count(*) FROM workflow_executions WHERE schedule_id IS NOT NULL'),
    scheduledRuns: sql('SELECT count(*) FROM workflow_executions WHERE schedule_id IS NOT NULL'),
    finalCounts: counts(),
    failedRuns: rows("SELECT id, workflow_id, status, failure_reason, created_at FROM workflow_executions WHERE status <> 'COMPLETED' ORDER BY id LIMIT 50"),
    // T3. One attempt is one (task, attempt number).
    attemptsStarted: sql("SELECT count(*) FROM audit_events WHERE action = 'TASK_STARTED'"),
    // The numbers begin at 1 again when a person retries a failed run, so each retry by a person opens a new round.
    attemptsRecordedTwice: sql(`SELECT count(*) FROM (SELECT 1 FROM (
        SELECT action, resource_id, metadata->>'attempt' AS attempt,
          count(*) FILTER (WHERE action = 'EXECUTION_RETRIED') OVER (PARTITION BY execution_id ORDER BY id) AS round
        FROM audit_events WHERE action IN ('TASK_STARTED', 'EXECUTION_RETRIED')) e
      WHERE action = 'TASK_STARTED' GROUP BY resource_id, attempt, round HAVING count(*) > 1) x`),
    runsRetriedByAPerson: sql("SELECT count(*) FROM audit_events WHERE action = 'EXECUTION_RETRIED'"),
    // Every attempt after the first must follow an event that ended the one before it.
    retries: sql(`SELECT count(*) FROM audit_events WHERE action = 'TASK_STARTED' AND (metadata->>'attempt')::int > 1`),
    retriesWithoutAReason: sql(`SELECT count(*) FROM (
        SELECT action, lag(action) OVER (PARTITION BY resource_id ORDER BY id) AS previous, (metadata->>'attempt')::int AS attempt
        FROM audit_events WHERE resource_type = 'TASK' AND action IN ('TASK_STARTED', 'TASK_RETRY_SCHEDULED', 'TASK_LEASE_EXPIRED')) x
      WHERE action = 'TASK_STARTED' AND attempt > 1 AND previous NOT IN ('TASK_RETRY_SCHEDULED', 'TASK_LEASE_EXPIRED')`),
    retryReasons: rows(`SELECT action || coalesce(' ' || (metadata->>'errorCategory'), '') AS reason, count(*) FROM audit_events
      WHERE action IN ('TASK_RETRY_SCHEDULED', 'TASK_LEASE_EXPIRED', 'TASK_OUTCOME_UNKNOWN', 'TASK_TIMED_OUT', 'STALE_RESULT_DISCARDED') GROUP BY 1`),
    tasksSucceededTwice: sql(`SELECT count(*) FROM (SELECT 1 FROM audit_events WHERE action = 'TASK_SUCCEEDED' GROUP BY resource_id HAVING count(*) > 1) x`),
    completedRunsWithAnUnfinishedTask: sql(`SELECT count(DISTINCT e.id) FROM workflow_executions e JOIN task_executions t ON t.execution_id = e.id
      WHERE e.status = 'COMPLETED' AND t.status <> 'SUCCEEDED'`),
    // By the order of the events, not by the times: started_at is when the claim began to look for a task, which can be a moment
    // before the task it finds became ready.
    tasksStartedBeforeADependencyEnded: sql(`WITH s AS (SELECT resource_id, min(id) FILTER (WHERE action = 'TASK_STARTED') AS started,
          min(id) FILTER (WHERE action = 'TASK_SUCCEEDED') AS succeeded FROM audit_events WHERE resource_type = 'TASK' GROUP BY 1)
      SELECT count(*) FROM task_dependencies d JOIN s t ON t.resource_id = d.task_execution_id JOIN s p ON p.resource_id = d.depends_on_task_id
      WHERE t.started < coalesce(p.succeeded, 9223372036854775807)`),
    emails: { requests: stub.mailRequests, differentEmails: stub.mails.size, tasksSent: sql("SELECT count(*) FROM email_deliveries WHERE status = 'SENT'"), tasks: sql('SELECT count(*) FROM email_deliveries') },
    ai: { requestsAtTheStandIn: stub.aiRequests, callsInTheLog: sql('SELECT count(*) FROM ai_requests'), results: proposals },
    windows: byWindow,
    api: { ...api },
    clientStarts: start,
  }
}

async function main() {
  event('begin', { scenario, minutes: opt.minutes, rate: opt.rate, jar: opt.jar })
  await startInfrastructure()
  const jar = scenario === 'upgrade' ? resolve(opt['old-jar']) : resolve(opt.jar)
  await ready(startNode('api', jar)) // alone first, so that one process runs the migrations
  for (const name of ['worker-1', 'worker-2', 'worker-3']) await startWorker(name, jar)
  await createWorkflows()
  const timers = [setInterval(sample, 30000), setInterval(watchAlerts, 2000)]
  startLoad()
  const t0 = Date.now()
  event('load-started', { schema: sql("SELECT to_json(max(version::int)) FROM flyway_schema_history WHERE version::int < 100") })
  const at = (fraction) => new Date(t0 + fraction * Number(opt.minutes) * 60000)
  const until = async (fraction) => { await sleep(Math.max(0, at(fraction) - Date.now())) }
  const windows = {}
  if (scenario === 'endurance') {
    const slowFor = Math.max(60000, Number(opt.minutes) * 60000 * 0.04)
    // The first 5 minutes of 120 are warm-up. Quiet windows: before the first fault and after the last one.
    windows.first = [at(5 / 120).toISOString(), at(35 / 120).toISOString()]
    windows.last = [at(90 / 120).toISOString(), at(1).toISOString()]
    windows.all = [at(0).toISOString(), at(1).toISOString()]
    await until(37 / 120)
    await fault('worker killed', killWorker)
    await until(48 / 120)
    await fault('database killed for 90 s', () => stopDatabase(90))
    await until(57 / 120)
    await fault('AI service slow (40 s)', () => slowService('aiDelay', 40000, slowFor))
    await until(68 / 120)
    await fault('email service slow (12 s)', async () => ({ ...await slowService('mailDelay', 12000, slowFor), ...await retryFailedEmails() }))
    await until(1)
  } else {
    const newJar = resolve(opt.jar)
    // An older version refuses a schema version it does not know when the demo accounts are configured (docs/runbook.md).
    const back = { SPRING_FLYWAY_IGNOREMIGRATIONPATTERNS: '*:future,*:missing' }
    const roll = async (name, target, env) => fault(name, async () => {
      const steps = []
      for (const node of ['worker-1', 'worker-2', 'worker-3', 'api']) {
        const old = nodes.get(node)
        const stopAt = Date.now()
        old.child.kill('SIGTERM')
        await exited(old)
        const stopped = Date.now()
        if (node === 'api') await ready(startNode(node, target, env))
        else await startWorker(node, target, env)
        steps.push({ node, secondsToStop: (stopped - stopAt) / 1000, secondsUntilReady: (Date.now() - stopped) / 1000 })
        if (node !== 'api') await sleep(20000) // old and new workers share the queue for a while
      }
      return { steps, schema: sql("SELECT to_json(max(version::int)) FROM flyway_schema_history WHERE version::int < 100") }
    })
    windows.all = [new Date(t0).toISOString(), null]
    await sleep(60000)
    await roll('update to the new version', newJar)
    await sleep(60000)
    await roll('back to the old version', jar, back)
    await sleep(60000)
    await roll('update again', newJar)
    await sleep(60000)
    windows.all[1] = now()
  }
  const checks = await verify(windows)
  await sleep(5000)
  timers.forEach(clearInterval)
  await sample()
  const result = { scenario, startedAt: new Date(t0).toISOString(), endedAt: now(), rate: Number(opt.rate), leaseMs: LEASE_MS, faults, alerts, checks }
  writeFileSync(join(out, 'result.json'), JSON.stringify(result, null, 2))
  const { api: _, ...short } = checks
  console.log(JSON.stringify(short, null, 2))
  event('end', { out })
}

const stopAll = () => { for (const n of nodes.values()) n.child.kill('SIGKILL'); stubServer.close(); stubServer.closeAllConnections() }
try {
  await main()
} catch (e) {
  event('failed', { message: String(e.stack ?? e) })
  process.exitCode = 1
} finally {
  // The database stays, so that the result can be checked again and restored from a backup. The next run removes it.
  stopAll()
  try { docker('rm', '-f', PROM) } catch { /* not there */ }
}
