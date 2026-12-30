#!/usr/bin/env node
// Starts docker-compose.scale.yml (two API containers, two worker containers, one PostgreSQL, nginx) and checks that the
// nodes work as one system, also while one API container is killed or stopped.
//   node scripts/multi-instance-test.mjs [--image orchestrix-app] [--seconds 90] [--keep]
// Everything runs on this computer. It says nothing about several machines or about losing the database.

import { execFile, execFileSync } from 'node:child_process'
import { randomBytes, randomUUID } from 'node:crypto'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs, promisify } from 'node:util'

const { values: opt } = parseArgs({
  options: { image: { type: 'string', default: 'orchestrix-app' }, seconds: { type: 'string', default: '90' }, keep: { type: 'boolean', default: false } },
})
const PORT = '18088'
const base = `http://localhost:${PORT}`
const env = {
  ...process.env,
  ORCHESTRIX_IMAGE: opt.image,
  ORCHESTRIX_SCALE_PORT: PORT,
  ORCHESTRIX_DB_PASSWORD: randomBytes(12).toString('hex'),
  ORCHESTRIX_JWT_SECRET: randomBytes(32).toString('hex'),
  ORCHESTRIX_FLYWAY_LOCATIONS: 'classpath:db/migration,classpath:db/seed',
}
const command = (args) => ['docker', ['compose', '-p', 'orchestrix-scale-test', '-f', 'docker-compose.scale.yml', ...args],
  { cwd: join(dirname(fileURLToPath(import.meta.url)), '..'), env, encoding: 'utf8', maxBuffer: 1 << 28 }]
const compose = (...args) => execFileSync(...command(args))
/** The same without stopping the load of this process while it waits. */
const composeMeanwhile = (...args) => promisify(execFile)(...command(args))
const sql = (query) => compose('exec', '-T', 'db', 'psql', '-U', 'orchestrix', '-d', 'orchestrix', '-At', '-c', query).trim()
const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

let failures = 0
function check(name, ok, detail = '') {
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? `  (${detail})` : ''}`)
  if (!ok) failures++
}
async function call(method, path, { token, body, headers } = {}) {
  const response = await fetch(base + path, {
    method,
    signal: AbortSignal.timeout(20000),
    headers: { 'Content-Type': 'application/json', 'X-Workspace-Id': '1', ...(token && { Authorization: `Bearer ${token}` }), ...headers },
    body: body && JSON.stringify(body),
  })
  const text = await response.text()
  return { status: response.status, body: text && response.headers.get('content-type')?.includes('json') ? JSON.parse(text) : null }
}
const login = async (email) => (await call('POST', '/api/v1/auth/login', { body: { email, password: 'orchestrix-demo' } })).body.token
/** How many requests each API container answered, from nginx's log. */
function answeredBy() {
  const nodes = {}
  for (const line of compose('logs', '--no-log-prefix', 'lb').split('\n')) {
    // After a failed first try the line names both addresses. The last one answered.
    const node = /node="([^"]+)"/.exec(line)?.[1].split(', ').at(-1)
    if (node && node !== '-') nodes[node] = (nodes[node] ?? 0) + 1
  }
  return nodes
}

const load = { runs: new Map(), attempts: 0, failedAttempts: 0, reads: 0, failedReads: 0, slowestStartMs: 0 }
/** What a careful client does: the same key again until there is an answer. */
async function startRun(token, workflow) {
  const key = randomUUID()
  const begin = Date.now()
  for (;;) {
    load.attempts++
    const r = await call('POST', `/api/v1/workflows/${workflow}/executions`, { token, headers: { 'Idempotency-Key': key } }).catch(() => null)
    if (r && (r.status === 200 || r.status === 201)) {
      load.runs.set(key, r.body.id)
      load.slowestStartMs = Math.max(load.slowestStartMs, Date.now() - begin)
      return
    }
    if (r && r.status < 500 && r.status !== 409 && r.status !== 429) throw new Error(`start answered ${r.status}`)
    load.failedAttempts++
    await sleep(500)
  }
}

try {
  console.log('Starting two API containers, two worker containers, PostgreSQL and nginx...')
  compose('up', '-d', '--wait', '--wait-timeout', '240')

  const token = await login('member@demo.local')
  const statuses = []
  for (let i = 0; i < 10; i++) statuses.push((await call('GET', '/api/v1/me', { token })).status)
  check('a token from one node works on both', statuses.every((s) => s === 200) && Object.keys(answeredBy()).length === 2, statuses.join(' '))

  const second = await login('member@demo.local')
  await call('POST', '/api/v1/auth/logout', { token: second })
  statuses.length = 0
  for (let i = 0; i < 10; i++) statuses.push((await call('GET', '/api/v1/me', { token: second })).status)
  check('a sign-out on one node counts on both at once', statuses.every((s) => s === 401), statuses.join(' '))
  check('metrics are not reachable through nginx', (await call('GET', '/actuator/prometheus')).status === 404)

  const created = await call('POST', '/api/v1/workflows', { token, body: { name: 'multi', definition: { schemaVersion: 1, tasks: [
    { id: 'a', type: 'http.mock', params: { endpoint: 'weather', city: 'Chennai' } },
    { id: 'b', type: 'text.transform', params: { operation: 'UPPERCASE', inputFrom: 'a' }, dependsOn: ['a'] }] } } })
  const workflow = created.body.id
  await call('POST', `/api/v1/workflows/${workflow}/publish`, { token })

  const pairs = await Promise.all(Array.from({ length: 20 }, async () => {
    const headers = { 'Idempotency-Key': randomUUID() }
    const answers = await Promise.all([1, 2].map(() => call('POST', `/api/v1/workflows/${workflow}/executions`, { token, headers })))
    return answers.map((a) => a.body?.id)
  }))
  check('the same key sent to both nodes at once starts one run', pairs.every(([a, b]) => a && a === b) && new Set(pairs.flat()).size === 20)

  // Steady load: 4 starts and 4 reads per second, while the API containers go away one after the other.
  const ms = Number(opt.seconds) * 1000
  const pending = []
  let loading = true
  const generator = (async () => {
    for (let i = 0; loading; i++) {
      pending.push(startRun(token, workflow))
      pending.push(call('GET', '/api/v1/workflows?size=5', { token }).then((r) => { load.reads++; if (r.status !== 200) load.failedReads++ }, () => { load.reads++; load.failedReads++ }))
      await sleep(250)
    }
  })()
  const phases = []
  const phase = async (name, action, wait) => {
    const before = { attempts: load.attempts, failedAttempts: load.failedAttempts, reads: load.reads, failedReads: load.failedReads }
    await action()
    await sleep(wait)
    phases.push({ name, ...Object.fromEntries(Object.entries(before).map(([k, v]) => [k, load[k] - v])) })
  }
  await phase('both API containers', async () => {}, ms / 5)
  await phase('api-1 killed (SIGKILL)', () => composeMeanwhile('kill', 'api-1'), ms / 5)
  await phase('api-1 started again', () => composeMeanwhile('up', '-d', '--wait', 'api-1'), ms / 5)
  await phase('api-2 stopped (SIGTERM)', () => composeMeanwhile('stop', 'api-2'), ms / 5)
  await phase('api-2 started again', () => composeMeanwhile('up', '-d', '--wait', 'api-2'), ms / 5)
  loading = false
  await generator
  await Promise.all(pending)
  console.table(phases)

  for (let i = 0; i < 60 && sql("SELECT count(*) FROM workflow_executions WHERE status NOT IN ('COMPLETED', 'FAILED')") !== '0'; i++) await sleep(1000)
  const ids = [...load.runs.values()]
  const stored = sql("SELECT count(*) FROM workflow_executions WHERE status = 'COMPLETED'")
  check('every accepted run is stored once and completed', new Set(ids).size === ids.length && Number(stored) === ids.length + 20,
    `${ids.length + 20} accepted, ${stored} completed`)
  check('no task started twice', sql(`SELECT count(*) FROM (SELECT 1 FROM audit_events WHERE action = 'TASK_STARTED'
    GROUP BY resource_id HAVING count(*) > 1) x`) === '0')
  const workers = sql("SELECT count(DISTINCT split_part(actor_label, '#', 1)) FROM audit_events WHERE action = 'TASK_STARTED'")
  check('both worker containers did part of the work', workers === '2', `${workers} workers`)
  const outage = phases.filter((p) => /killed|stopped/.test(p.name))
  check('the other API container kept answering', outage.every((p) => p.reads - p.failedReads > p.reads * 0.9))
  console.log(`Slowest accepted start, with repeats by the client: ${load.slowestStartMs} ms. Answers per address: ${JSON.stringify(answeredBy())}`)
} catch (e) {
  check('the test ran to its end', false, String(e.stack ?? e).slice(0, 600))
} finally {
  if (!opt.keep) { try { compose('down', '-v', '--timeout', '5') } catch { /* already gone */ } }
}
console.log(failures === 0 ? '\nMULTI-INSTANCE TEST PASSED' : `\nMULTI-INSTANCE TEST FAILED (${failures})`)
process.exit(failures === 0 ? 0 : 1)
