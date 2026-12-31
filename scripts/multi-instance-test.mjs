#!/usr/bin/env node
// Starts docker-compose.scale.yml (two API containers, two worker containers, one PostgreSQL, nginx) and checks that the
// nodes work as one system, also while one API container is killed or stopped. With --kafka also one Kafka broker.
//   node scripts/multi-instance-test.mjs [--image orchestrix-app] [--seconds 90] [--kafka] [--keep]
// Everything runs on this computer. It says nothing about several machines or about losing the database.

import { execFile, execFileSync } from 'node:child_process'
import { randomBytes, randomUUID } from 'node:crypto'
import { mkdtempSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs, promisify } from 'node:util'

const { values: opt } = parseArgs({
  options: { image: { type: 'string', default: 'orchestrix-app' }, seconds: { type: 'string', default: '90' }, kafka: { type: 'boolean', default: false }, keep: { type: 'boolean', default: false } },
})
const PORT = '18088'
const base = `http://localhost:${PORT}`
// The test also talks to each API container directly, to choose which one answers. Only this test opens these ports.
const NODES = ['http://localhost:18091', 'http://localhost:18092']
const ports = join(mkdtempSync(join(tmpdir(), 'orchestrix-scale-')), 'ports.yml')
writeFileSync(ports, `services:
  api-1: { ports: ["127.0.0.1:18091:8080"] }
  api-2: { ports: ["127.0.0.1:18092:8080"] }
`)
const env = {
  ...process.env,
  ORCHESTRIX_IMAGE: opt.image,
  ORCHESTRIX_SCALE_PORT: PORT,
  ORCHESTRIX_DB_PASSWORD: randomBytes(12).toString('hex'),
  ORCHESTRIX_JWT_SECRET: randomBytes(32).toString('hex'),
  ORCHESTRIX_FLYWAY_LOCATIONS: 'classpath:db/migration,classpath:db/seed',
  ORCHESTRIX_KAFKA_ENABLED: String(opt.kafka),
}
const command = (args) => ['docker', ['compose', '-p', 'orchestrix-scale-test', '-f', 'docker-compose.scale.yml', '-f', ports, ...(opt.kafka ? ['--profile', 'kafka'] : []), ...args],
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
async function call(method, path, { token, body, headers, node = base } = {}) {
  const response = await fetch(node + path, {
    method,
    signal: AbortSignal.timeout(20000),
    headers: { 'Content-Type': 'application/json', 'X-Workspace-Id': '1', ...(token && { Authorization: `Bearer ${token}` }), ...headers },
    body: body && JSON.stringify(body),
  })
  const text = await response.text()
  return { status: response.status, body: text && response.headers.get('content-type')?.includes('json') ? JSON.parse(text) : null }
}
const login = async (email, node, password = 'orchestrix-demo') => (await call('POST', '/api/v1/auth/login', { node, body: { email, password } })).body?.token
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

/** The events of both API nodes and both workers go through one topic. Kafka may deliver twice (at least once), PostgreSQL decides. */
async function checkKafka() {
  const kafka = (tool, ...args) => compose('exec', '-T', 'kafka', `/opt/kafka/bin/${tool}.sh`, '--bootstrap-server', 'localhost:9092', ...args)
  for (let i = 0; i < 60 && sql('SELECT count(*) FROM outbox_events WHERE published_at IS NULL') !== '0'; i++) await sleep(1000)
  const [events, unsent, setAside] = sql('SELECT count(*), count(*) FILTER (WHERE published_at IS NULL), count(*) FILTER (WHERE failed_at IS NOT NULL) FROM outbox_events').split('|').map(Number)
  check('Kafka: every event in the outbox was sent', events > 0 && unsent === 0 && setAside === 0, `${events} events, ${unsent} unsent, ${setAside} set aside`)

  let group = ''
  for (let i = 0; i < 20; i++) {
    group = kafka('kafka-consumer-groups', '--describe', '--group', 'orchestrix-workers')
    if (lag(group) === 0) break
    await sleep(1000)
  }
  const hosts = new Set(group.split('\n').map((line) => /\s\/(\S+)\s/.exec(line)?.[1]).filter(Boolean))
  check('Kafka: both worker nodes share the group and have read everything', lag(group) === 0 && hosts.size === 2, `lag ${lag(group)}, ${hosts.size} worker nodes`)

  const received = kafka('kafka-console-consumer', '--topic', 'orchestrix.events', '--from-beginning', '--timeout-ms', '8000')
    .split('\n').filter((line) => line.startsWith('{')).map((line) => JSON.parse(line).eventId)
  check('Kafka: the topic holds every event of the outbox', new Set(received).size === events, `${received.length} messages, ${received.length - new Set(received).size} sent twice`)
  const [ready, handled] = sql(`SELECT (SELECT count(*) FROM outbox_events WHERE aggregate_type = 'TASK' AND payload -> 'data' ->> 'status' = 'READY'),
    (SELECT count(*) FROM inbox_events)`).split('|').map(Number)
  check('Kafka: each READY event was handled exactly once by the inbox', ready > 0 && ready === handled, `${ready} READY events, ${handled} handled`)
}
const lag = (group) => group.split('\n').filter((line) => /orchestrix\.events\s/.test(line)).reduce((sum, line) => sum + Number(line.trim().split(/\s+/)[5]), 0)

try {
  console.log(`Starting two API containers, two worker containers, PostgreSQL${opt.kafka ? ', Kafka' : ''} and nginx...`)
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
    const answers = await Promise.all(NODES.map((node) => call('POST', `/api/v1/workflows/${workflow}/executions`, { node, token, headers })))
    return answers.map((a) => a.body?.id)
  }))
  check('the same key sent to both nodes at once starts one run', pairs.every(([a, b]) => a && a === b) && new Set(pairs.flat()).size === 20)

  // --- one state, two nodes: every step is checked on the node that did not do it ---
  const [one, two] = NODES
  const status = async (node, token) => (await call('GET', '/api/v1/me', { node, token })).status
  const both = async (token) => (await Promise.all(NODES.map((node) => status(node, token)))).join(' ')

  const phone = await login('member@demo.local', one)
  const laptop = await login('member@demo.local', two)
  await call('POST', '/api/v1/auth/logout', { node: one, token: phone })
  check('signing out on node 1 ends only that session, on both nodes', await both(phone) === '401 401' && await both(laptop) === '200 200')

  // Two more accounts, because an approval can need a third and a fourth person.
  const password = randomBytes(12).toString('hex')
  const admin = await login('admin@demo.local', one)
  for (const [name, node] of [['carol', one], ['dave', two]]) {
    await call('POST', '/api/v1/auth/register', { node, body: { email: `${name}@test.local`, password, displayName: name } })
    await call('POST', '/api/v1/members', { node: node === one ? two : one, token: admin, body: { email: `${name}@test.local`, role: 'OPERATOR' } })
  }
  const carol = await login('carol@test.local', two, password)
  const dave = await login('dave@test.local', one, password)

  const gated = (await call('POST', '/api/v1/workflows', { node: one, token: admin, body: { name: 'gated', definition: { schemaVersion: 1, tasks: [
    { id: 'send', type: 'notify.mock', params: { channel: 'EMAIL', message: 'x' } }] } } })).body.id // written by admin
  await call('POST', `/api/v1/workflows/${gated}/publish`, { node: two, token: carol }) // published by carol
  const startGated = async (node, token) => (await call('POST', `/api/v1/workflows/${gated}/executions`, { node, token })).body.id
  const read = async (node, token, run) => (await call('GET', `/api/v1/executions/${run}`, { node, token })).body
  const decide = async (node, token, run, decision) => {
    const open = (await read(two, admin, run)).approvals.find((a) => a.status === 'PENDING')
    return open ? (await call('POST', `/api/v1/approvals/${open.id}/${decision}`, { node, token, body: {} })).status : 'none pending'
  }
  const until = async (done) => { for (let i = 0; i < 60; i++) { if (await done()) return true; await sleep(500) } return false }

  const run = await startGated(one, token) // started by member
  const refused = [await decide(two, token, run, 'approve'), await decide(two, admin, run, 'approve'), await decide(one, carol, run, 'approve')]
  check('starter, author and publisher cannot approve, each on the node that did not see their part', refused.join(' ') === '403 403 403', refused.join(' '))
  const rejected = await decide(one, dave, run, 'reject')
  const retried = (await call('POST', `/api/v1/executions/${run}/retry`, { node: one, token: carol })).status
  check('a run that dave rejected on node 1 can be retried by carol, and dave can then approve it on node 2',
    String(rejected).startsWith('2') && String(retried).startsWith('2') && String(await decide(two, dave, run, 'approve')).startsWith('2')
    && await until(async () => (await read(one, admin, run)).status === 'COMPLETED'), `reject ${rejected}, retry ${retried}`)

  // Two answers for the same approval at the same moment, one on each node.
  let decidedOnce = 0
  const outcomes = {}
  for (let i = 0; i < 20; i++) {
    const id = await startGated(NODES[i % 2], token)
    const open = (await read(one, dave, id)).approvals[0].id
    const second = i % 2 ? 'approve' : 'reject'
    const answers = await Promise.all([['approve', one], [second, two]].map(([decision, node]) =>
      call('POST', `/api/v1/approvals/${open}/${decision}`, { node, token: dave, body: {} }).then((r) => r.status)))
    if (answers.filter((a) => a < 300).length === 1 && answers.includes(409)) decidedOnce++
    outcomes[answers.join(' ')] = (outcomes[answers.join(' ')] ?? 0) + 1
  }
  check('two decisions at once on two nodes: one counts, the other gets 409', decidedOnce === 20, JSON.stringify(outcomes))
  await until(async () => sql("SELECT count(*) FROM workflow_executions WHERE status NOT IN ('COMPLETED', 'FAILED')") === '0')
  check('each decision is recorded once, and an approved step ran once', sql(`SELECT count(*) FROM (
      SELECT a.id FROM approval_requests a JOIN workflow_executions e ON e.id = a.execution_id WHERE e.workflow_id = ${gated}
        AND ((SELECT count(*) FROM audit_events d WHERE d.action IN ('APPROVAL_GRANTED', 'APPROVAL_REJECTED') AND (d.metadata ->> 'approvalId')::bigint = a.id) <> 1
          OR (SELECT count(*) FROM audit_events x WHERE x.action = 'TASK_STARTED' AND x.resource_id = a.task_execution_id)
             <> (CASE WHEN EXISTS (SELECT 1 FROM approval_requests ok WHERE ok.task_execution_id = a.task_execution_id AND ok.status = 'APPROVED') THEN 1 ELSE 0 END))) wrong`) === '0')

  // An account that is disabled, or gets a new password, is signed out on both nodes.
  sql("UPDATE users SET status = 'DISABLED' WHERE email = 'carol@test.local'")
  check('a disabled account is refused on both nodes', await both(carol) === '401 401' && !(await login('carol@test.local', one, password)))
  sql("UPDATE users SET password_hash = (SELECT password_hash FROM users WHERE email = 'member@demo.local') WHERE email = 'dave@test.local'")
  check('a new password ends the old sessions on both nodes', await both(dave) === '401 401' && await both(await login('dave@test.local', two)) === '200 200')

  // A schedule fires once per minute, although two workers look for it.
  const every = await call('POST', '/api/v1/schedules', { node: two, token, body: { workflowId: workflow, cron: '* * * * *', timezone: 'UTC' } })
  check('a schedule made on node 2 is listed on node 1', (await call('GET', '/api/v1/schedules', { node: one, token })).body.some((x) => x.id === every.body.id))
  const earlier = Number(sql('SELECT count(*) FROM workflow_executions WHERE schedule_id IS NULL'))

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

  const ids = [...load.runs.values()]
  // The first fire comes within a minute after the schedule was made, the last one at most a minute ago (plus a few seconds to notice it).
  const fires = sql(`SELECT count(*), count(DISTINCT e.scheduled_for), extract(epoch FROM max(e.scheduled_for) - min(e.scheduled_for)) / 60 + 1,
      min(e.scheduled_for) <= min(s.created_at) + interval '61 s' AND max(e.scheduled_for) >= now() - interval '70 s'
    FROM workflow_executions e JOIN workflow_schedules s ON s.id = e.schedule_id`).split('|')
  check('the schedule fired once for each minute, and no minute is missing', Number(fires[0]) >= 1 && Number(fires[0]) === Number(fires[1]) && Number(fires[1]) === Number(fires[2]) && fires[3] === 't',
    `${fires[0]} runs for ${Number(fires[2])} minutes`)
  // Off from here, or a run that starts between two of the counts below looks like an error.
  const off = await call('PATCH', `/api/v1/schedules/${every.body.id}`, { token, body: { enabled: false } })
  if (off.status !== 200) throw new Error(`switching the schedule off answered ${off.status}`)
  for (let i = 0; i < 60 && sql("SELECT count(*) FROM workflow_executions WHERE status NOT IN ('COMPLETED', 'FAILED')") !== '0'; i++) await sleep(1000)
  const stored = Number(sql('SELECT count(*) FROM workflow_executions WHERE schedule_id IS NULL')) - earlier
  const completed = Number(sql(`SELECT count(*) FROM workflow_executions WHERE status = 'COMPLETED' AND id IN (${ids.join(',')})`))
  check('every run accepted under load is stored once and completed', new Set(ids).size === ids.length && stored === ids.length && completed === ids.length,
    `${ids.length} accepted, ${stored} stored, ${completed} completed`)
  check('no task started twice', sql(`SELECT count(*) FROM (SELECT 1 FROM audit_events WHERE action = 'TASK_STARTED'
    GROUP BY resource_id HAVING count(*) > 1) x`) === '0')
  const workers = sql("SELECT count(DISTINCT split_part(actor_label, '#', 1)) FROM audit_events WHERE action = 'TASK_STARTED'")
  check('both worker containers did part of the work', workers === '2', `${workers} workers`)
  const outage = phases.filter((p) => /killed|stopped/.test(p.name))
  const failed = {}
  for (const line of compose('logs', '--no-log-prefix', 'lb').split('\n')) {
    if (!/^5\d\d /.test(line)) continue
    const what = line.trim().replace(/workflows\/\d+/, 'workflows/{id}')
    failed[what] = (failed[what] ?? 0) + 1
  }
  if (Object.keys(failed).length) console.log('Answers of nginx with a server error:', failed)
  if (opt.kafka) await checkKafka()
  check('the other API container kept answering', outage.every((p) => p.reads - p.failedReads > p.reads * 0.9))
  console.log(`Slowest accepted start, with repeats by the client: ${load.slowestStartMs} ms. Answers per address: ${JSON.stringify(answeredBy())}`)
} catch (e) {
  check('the test ran to its end', false, String(e.stack ?? e).slice(0, 600))
} finally {
  if (!opt.keep) { try { compose('down', '-v', '--timeout', '5') } catch { /* already gone */ } }
}
console.log(failures === 0 ? '\nMULTI-INSTANCE TEST PASSED' : `\nMULTI-INSTANCE TEST FAILED (${failures})`)
process.exit(failures === 0 ? 0 : 1)
