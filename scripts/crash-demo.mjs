#!/usr/bin/env node
// Worker crash demo: one API process and three worker processes share one PostgreSQL. You start 8
// workflow runs, kill a worker in the middle of a task, and watch the other two finish everything.
//
//   node scripts/crash-demo.mjs          opens a page with the live view and a Kill button
//   node scripts/crash-demo.mjs --auto   no page needed: kills worker 2 by itself, exits 1 if a check fails
//
// Needs JDK 21, Node 20.12+ and Docker (or any PostgreSQL that ORCHESTRIX_DB_URL points to).
// The database password comes from ORCHESTRIX_DB_PASSWORD in your shell or, like in Docker Compose, from .env.
// It keeps its data in a separate "crash_demo" schema, so your development data is not touched.
// Nothing here is simulated: the kill ends an operating system process with no chance to clean up,
// and every number on the page is read back through the OrchestriX API. See docs/crash-demo.md.

import { spawn, spawnSync } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { createWriteStream, existsSync, mkdirSync, readFileSync, readdirSync, statSync } from 'node:fs'
import { createServer } from 'node:http'
import { connect } from 'node:net'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseEnv } from 'node:util'

const root = join(dirname(fileURLToPath(import.meta.url)), '..')
const backend = join(root, 'backend')
const logDir = join(backend, 'target', 'crash-demo')
const windows = process.platform === 'win32'
const auto = process.argv.includes('--auto')

const PAGE_PORT = Number(process.env.CRASH_DEMO_PORT ?? 8090)
const API_PORT = PAGE_PORT + 1
const WORKERS = 3
const RUNS = 8
const TASK_SECONDS = 3
const LEASE_MS = 8000 // the normal setting is 30 s; shorter here so nobody has to wait for it
const DB_URL = process.env.ORCHESTRIX_DB_URL ?? 'jdbc:postgresql://localhost:5432/orchestrix'
const DB_PASSWORD = process.env.ORCHESTRIX_DB_PASSWORD || passwordFromEnvFile()
const PASSWORD = process.env.ORCHESTRIX_DEMO_PASSWORD ?? 'orchestrix-demo'

const DEFINITION = {
  schemaVersion: 1,
  tasks: [
    { id: 'fetch', type: 'http.mock', params: { endpoint: 'weather', city: 'Chennai' } },
    { id: 'enrich', type: 'demo.wait', params: { seconds: TASK_SECONDS, inputFrom: 'fetch' }, dependsOn: ['fetch'] },
    { id: 'score', type: 'demo.wait', params: { seconds: TASK_SECONDS, inputFrom: 'fetch' }, dependsOn: ['fetch'] },
    { id: 'report', type: 'demo.wait', params: { seconds: TASK_SECONDS, inputFrom: 'enrich' }, dependsOn: ['enrich', 'score'] },
  ],
}
const TASKS_PER_RUN = DEFINITION.tasks.length

const nodes = [] // { name, port, process, pid, workerId, killedAt }
const state = { phase: 'starting', runs: [], events: [], checks: null, startedAt: null, finishedAt: null }
let token
let workflowId

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
const workers = () => nodes.filter((n) => n.name !== 'api')
// A lease owner is the worker's id plus the slot that runs the task: "worker-ab12cd34#0".
const workerOf = (leaseOwner) => leaseOwner?.split('#')[0]
const workerName = (leaseOwner) => workers().find((w) => w.workerId === workerOf(leaseOwner))?.name ?? leaseOwner

// --- starting the processes ----------------------------------------------------------------------

function newestChange(dir) {
  return Math.max(...readdirSync(dir, { withFileTypes: true }).map((e) => {
    const path = join(dir, e.name)
    return e.isDirectory() ? newestChange(path) : statSync(path).mtimeMs
  }), 0)
}

function findJar() {
  const target = join(backend, 'target')
  const name = existsSync(target) && readdirSync(target).find((f) => /^orchestrix-backend-.*\.jar$/.test(f))
  return name ? join(target, name) : null
}

function buildJar() {
  const jar = findJar()
  const changed = Math.max(newestChange(join(backend, 'src', 'main')), statSync(join(backend, 'pom.xml')).mtimeMs)
  if (jar && statSync(jar).mtimeMs > changed) return jar
  console.log('Building the backend (a few minutes the first time)...')
  const args = ['-q', '-B', '-DskipTests', 'package']
  const result = windows
    ? spawnSync(`mvnw.cmd ${args.join(' ')}`, { cwd: backend, stdio: 'inherit', shell: true })
    : spawnSync('sh', ['./mvnw', ...args], { cwd: backend, stdio: 'inherit' })
  if (result.status !== 0) throw new Error('The backend build failed (see above).')
  return findJar()
}

function passwordFromEnvFile() {
  const file = join(root, '.env')
  return existsSync(file) ? parseEnv(readFileSync(file, 'utf8')).ORCHESTRIX_DB_PASSWORD : undefined
}

function portOpen(host, port) {
  return new Promise((resolve) => {
    const socket = connect({ host, port, timeout: 1500 })
    const done = (open) => { socket.destroy(); resolve(open) }
    socket.once('connect', () => done(true)).once('error', () => done(false)).once('timeout', () => done(false))
  })
}

async function ensureDatabase() {
  if (!DB_PASSWORD) throw new Error('No database password. Copy .env.example to .env and set ORCHESTRIX_DB_PASSWORD in it.')
  const { hostname, port } = new URL(DB_URL.replace(/^jdbc:/, ''))
  if (await portOpen(hostname, Number(port || 5432))) return
  console.log('Starting PostgreSQL with Docker Compose...')
  const result = spawnSync('docker', ['compose', 'up', '-d', '--wait', 'db'], { cwd: root, stdio: 'inherit' })
  if (result.status !== 0) throw new Error('PostgreSQL is not reachable. Is Docker Desktop running?')
}

function startNode(name, port, jar, jwtSecret) {
  const isWorker = name !== 'api'
  const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin', 'java') : 'java'
  const child = spawn(java, ['-Xmx192m', '-XX:+UseSerialGC', '-XX:TieredStopAtLevel=1', '-jar', jar], {
    env: {
      ...process.env,
      SPRING_PROFILES_ACTIVE: '',
      SERVER_ADDRESS: '127.0.0.1',
      ORCHESTRIX_SERVER_PORT: String(port),
      ORCHESTRIX_DB_URL: `${DB_URL}${DB_URL.includes('?') ? '&' : '?'}currentSchema=crash_demo`,
      ORCHESTRIX_DB_PASSWORD: DB_PASSWORD,
      SPRING_FLYWAY_DEFAULT_SCHEMA: 'crash_demo',
      ORCHESTRIX_FLYWAY_LOCATIONS: 'classpath:db/migration,classpath:db/seed', // this script signs in as a demo user
      ORCHESTRIX_DB_POOL_SIZE: '4',
      ORCHESTRIX_JWT_SECRET: jwtSecret,
      ORCHESTRIX_WAIT_TOOL_ENABLED: 'true',
      ORCHESTRIX_WORKER_ENABLED: String(isWorker),
      ORCHESTRIX_WORKER_CONCURRENCY: '1', // one task per worker, so the page shows exactly what a kill interrupts
      ORCHESTRIX_WORKER_POLL_MS: '250',
      ORCHESTRIX_WORKER_LEASE_MS: String(LEASE_MS),
      ORCHESTRIX_LEASE_RECOVERY_MS: '1000',
      ORCHESTRIX_KAFKA_ENABLED: 'false',
      ORCHESTRIX_AI_PROVIDER: 'fake',
    },
    stdio: ['ignore', 'pipe', 'pipe'],
  })
  const node = { name, port, process: child, pid: null, workerId: null, killedAt: null }
  const log = createWriteStream(join(logDir, `${name.replace(' ', '-')}.log`))
  child.stdout.on('data', (chunk) => {
    log.write(chunk)
    // Java reports its own process id. On Windows "java" can be a launcher with a different id.
    node.pid ??= Number(/with PID (\d+)/.exec(chunk)?.[1]) || null
  })
  child.stderr.on('data', (chunk) => log.write(chunk))
  child.on('error', (error) => fail(new Error(`Could not start Java: ${error.message}. Is JDK 21 installed?`)))
  child.on('exit', () => {
    if (!node.killedAt && !stopping) fail(new Error(`${name} stopped by itself. See ${logDir}`))
  })
  nodes.push(node)
  return node
}

async function waitUntilUp(node) {
  for (let i = 0; i < 360; i++) {
    const response = await fetch(`http://127.0.0.1:${node.port}/actuator/health`).catch(() => null)
    if (response?.ok && node.pid) return
    await sleep(500)
  }
  throw new Error(`${node.name} did not start in 3 minutes. See ${logDir}`)
}

let stopping = false
function stopAll() {
  stopping = true
  for (const node of nodes) {
    if (node.killedAt) continue
    try { process.kill(node.pid ?? node.process.pid, 'SIGKILL') } catch { /* already gone */ }
  }
}

function fail(error) {
  if (stopping) return
  console.error(`\n${error.message}`)
  stopAll()
  process.exit(1)
}

// --- OrchestriX API ------------------------------------------------------------------------------

async function api(method, path, { body, headers, port = API_PORT } = {}) {
  const response = await fetch(`http://127.0.0.1:${port}/api/v1${path}`, {
    method,
    headers: {
      'Content-Type': 'application/json',
      'X-Workspace-Id': '1',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...headers,
    },
    body: body && JSON.stringify(body),
  })
  const text = await response.text()
  if (!response.ok) throw new Error(`${method} ${path} -> ${response.status} ${text}`)
  return text ? JSON.parse(text) : null
}

async function prepareWorkflow() {
  token = (await api('POST', '/auth/login', { body: { email: 'admin@demo.local', password: PASSWORD } })).token
  // A demo stopped halfway leaves open runs behind; the workers should not spend time on those.
  for (const old of (await api('GET', '/workflows')).filter((w) => w.name.startsWith('Crash demo'))) {
    for (const run of await api('GET', `/workflows/${old.id}/executions`)) {
      if (run.status === 'RUNNING') await api('POST', `/executions/${run.id}/cancel`)
    }
  }
  const name = `Crash demo ${new Date().toISOString().slice(0, 19).replace('T', ' ')}`
  workflowId = (await api('POST', '/workflows', { body: { name, definition: DEFINITION } })).id
  await api('POST', `/workflows/${workflowId}/publish`)
}

// --- the demo itself -----------------------------------------------------------------------------

async function startRuns() {
  if (state.phase !== 'ready') return
  state.phase = 'running'
  state.startedAt = Date.now()
  const started = await Promise.all(Array.from({ length: RUNS }, () => api('POST', `/workflows/${workflowId}/executions`)))
  state.runs = started.sort((a, b) => a.id - b.id)
  watch().catch(fail)
}

/** SIGKILL (TerminateProcess on Windows): the JVM gets no signal it can react to, so nothing is cleaned up. */
function killWorker(name) {
  const node = workers().find((w) => w.name === name)
  if (state.phase !== 'running' || !node || node.killedAt || workers().filter((w) => !w.killedAt).length === 1) return
  process.kill(node.pid, 'SIGKILL')
  node.killedAt = Date.now()
  console.log(`Killed ${node.name} (process ${node.pid}, ${node.workerId})`)
}

async function watch() {
  while (state.phase === 'running') {
    const runs = await Promise.all(state.runs.map((r) => api('GET', `/executions/${r.id}`)))
    const timelines = await Promise.all(runs.map((r) => api('GET', `/executions/${r.id}/timeline`)))
    state.runs = runs
    state.events = timelines.flatMap((timeline, i) => timeline.map((e) => ({
      id: e.id, at: Date.parse(e.at), run: i + 1, action: e.action, task: e.details?.taskKey ?? null,
      worker: e.actorType === 'WORKER' ? workerName(e.actorLabel) : null,
      previousWorker: e.details?.previousOwner ? workerName(e.details.previousOwner) : null,
      attempt: e.details?.attempt ?? null,
    }))).sort((a, b) => a.id - b.id)
    if (runs.every((r) => ['COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT'].includes(r.status))) {
      state.checks = await checkResults()
      state.finishedAt = Math.max(...state.events.map((e) => e.at))
      state.phase = 'finished'
      return
    }
    await sleep(250)
  }
}

/** Every check reads the stored task states and audit trail, not what this script remembers doing. */
async function checkResults() {
  const total = RUNS * TASKS_PER_RUN
  const count = (action, run, task) => state.events.filter((e) => e.action === action && e.run === run && e.task === task).length
  const tasks = state.runs.flatMap((r, i) => r.tasks.map((t) => ({ ...t, run: i + 1 })))
  const succeeded = tasks.filter((t) => t.status === 'SUCCEEDED').length
  const once = tasks.filter((t) => count('TASK_SUCCEEDED', t.run, t.taskKey) === 1).length
  const interrupted = state.events.filter((e) => e.action === 'TASK_LEASE_EXPIRED')
  const isInterrupted = (t) => interrupted.some((e) => e.run === t.run && e.task === t.taskKey)
  const killed = workers().filter((w) => w.killedAt)
  const stillUp = await Promise.all(killed.map((w) => portOpen('127.0.0.1', w.port)))

  const checks = [
    { ok: state.runs.every((r) => r.status === 'COMPLETED'), text: `${state.runs.filter((r) => r.status === 'COMPLETED').length} of ${RUNS} runs completed` },
    { ok: succeeded === total, text: `${succeeded} of ${total} tasks succeeded, ${total - succeeded} lost` },
    { ok: once === total, text: `${once} of ${total} tasks have exactly one recorded result` },
    { ok: tasks.every((t) => isInterrupted(t) || t.attemptCount === 1), text: 'No other task had to run again' },
  ]
  for (const w of killed) checks.push({ ok: !stillUp[killed.indexOf(w)], text: `${capital(w.name)} stayed dead the whole time` })
  for (const e of interrupted) {
    const done = state.events.find((x) => x.action === 'TASK_SUCCEEDED' && x.run === e.run && x.task === e.task)
    checks.push({
      ok: Boolean(done) && done.worker !== e.previousWorker,
      text: `Run ${e.run} ${e.task}: started by ${e.previousWorker}, finished by ${done?.worker ?? 'nobody'}`,
    })
  }
  return checks
}

const capital = (s) => s[0].toUpperCase() + s.slice(1)

function snapshot() {
  const running = state.runs.flatMap((r, i) => r.tasks.filter((t) => t.status === 'RUNNING').map((t) => ({ ...t, run: i + 1 })))
  return {
    now: Date.now(), phase: state.phase, startedAt: state.startedAt, finishedAt: state.finishedAt,
    leaseMs: LEASE_MS, taskSeconds: TASK_SECONDS, checks: state.checks,
    workers: workers().map((w) => {
      const task = running.find((t) => workerOf(t.leaseOwner) === w.workerId)
      return {
        name: w.name, pid: w.pid, workerId: w.workerId, killedAt: w.killedAt,
        finished: state.events.filter((e) => e.action === 'TASK_SUCCEEDED' && e.worker === w.name).length,
        task: task ? { run: task.run, key: task.taskKey, attempt: task.attemptCount, leaseExpiresAt: Date.parse(task.leaseExpiresAt) } : null,
      }
    }),
    runs: state.runs.map((r) => ({
      id: r.id, status: r.status,
      tasks: r.tasks.map((t) => ({ key: t.taskKey, status: t.status, attempt: t.attemptCount, worker: t.leaseOwner && workerName(t.leaseOwner) })),
    })),
    events: state.events,
  }
}

// --- the page ------------------------------------------------------------------------------------

const FILES = {
  '/': [join(root, 'scripts', 'crash-demo.html'), 'text/html; charset=utf-8'],
  '/logo-mark.png': [join(root, 'frontend', 'src', 'assets', 'logo-mark.png'), 'image/png'],
  '/logo-wordmark.png': [join(root, 'frontend', 'src', 'assets', 'logo-wordmark.png'), 'image/png'],
}

function servePage() {
  const server = createServer(async (request, response) => {
    const send = (status, type, body) => response.writeHead(status, { 'Content-Type': type, 'Cache-Control': 'no-store' }).end(body)
    const url = new URL(request.url, `http://localhost:${PAGE_PORT}`)
    if (request.method === 'GET' && FILES[url.pathname]) return send(200, FILES[url.pathname][1], readFileSync(FILES[url.pathname][0]))
    if (request.method === 'GET' && url.pathname === '/state') return send(200, 'application/json', JSON.stringify(snapshot()))
    // The custom header stops other websites open in the same browser from pressing these buttons.
    if (request.method === 'POST' && request.headers['x-crash-demo'] === '1') {
      if (url.pathname === '/start') await startRuns().catch(fail)
      if (url.pathname === '/kill') killWorker(url.searchParams.get('worker'))
      return send(204, 'text/plain')
    }
    send(404, 'text/plain', 'Not found')
  })
  server.on('error', (error) => fail(new Error(`Port ${PAGE_PORT} is not available (${error.code}). Set CRASH_DEMO_PORT to another one.`)))
  server.listen(PAGE_PORT, '127.0.0.1')
}

function openBrowser(url) {
  const [command, args] = windows ? ['cmd', ['/c', 'start', '', url]] : [process.platform === 'darwin' ? 'open' : 'xdg-open', [url]]
  spawn(command, args, { stdio: 'ignore', detached: true }).on('error', () => {}).unref()
}

async function runAutomatically() {
  await startRuns()
  const victim = () => snapshot().workers[1].task
  // Wait until worker 2 is about a second into a slow task that is not one of the first ones.
  while (state.phase === 'running') {
    const task = victim()
    if (task && task.key !== 'fetch' && Date.now() - state.startedAt > 4000
      && task.leaseExpiresAt - Date.now() < LEASE_MS - 1000 && task.leaseExpiresAt - Date.now() > LEASE_MS - 2000) {
      console.log(`Worker 2 is in the middle of run ${task.run} ${task.key}`)
      killWorker('worker 2')
      break
    }
    await sleep(100)
  }
  while (state.phase === 'running') await sleep(250)
  const expired = state.events.find((e) => e.action === 'TASK_LEASE_EXPIRED')
  const victimNode = workers()[1]
  const again = expired && state.events.find((e) => e.action === 'TASK_STARTED' && e.run === expired.run && e.task === expired.task && e.attempt > 1)
  if (again) console.log(`Another worker took the task over ${((again.at - victimNode.killedAt) / 1000).toFixed(1)} s after the kill`)
  console.log(`All runs finished in ${((state.finishedAt - state.startedAt) / 1000).toFixed(1)} s\n`)
  const checks = [...state.checks, { ok: Boolean(expired), text: 'The kill really interrupted a task' }]
  for (const c of checks) console.log(`${c.ok ? 'PASS' : 'FAIL'}  ${c.text}`)
  stopAll()
  process.exit(checks.every((c) => c.ok) ? 0 : 1)
}

process.on('SIGINT', () => { stopAll(); process.exit(0) })
process.on('SIGTERM', () => { stopAll(); process.exit(0) })

try {
  mkdirSync(logDir, { recursive: true })
  await ensureDatabase()
  const jar = buildJar()
  const secret = randomBytes(32).toString('hex')
  console.log('Starting the API and 3 workers (4 Java processes)...')
  await waitUntilUp(startNode('api', API_PORT, jar, secret)) // first and alone: it creates the tables
  await Promise.all(Array.from({ length: WORKERS }, (_, i) => waitUntilUp(startNode(`worker ${i + 1}`, API_PORT + 1 + i, jar, secret))))
  await prepareWorkflow()
  for (const w of workers()) w.workerId = (await api('GET', '/admin/workers/health', { port: w.port })).localWorkerId
  for (const n of nodes) console.log(`  ${n.name.padEnd(9)} process ${n.pid}  port ${n.port}  ${n.workerId ?? ''}`)
  state.phase = 'ready'
  if (auto) {
    await runAutomatically()
  } else {
    servePage()
    console.log(`\nOpen http://localhost:${PAGE_PORT}   (Ctrl+C here stops everything)`)
    openBrowser(`http://localhost:${PAGE_PORT}`)
  }
} catch (error) {
  fail(error)
}
