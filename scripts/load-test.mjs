#!/usr/bin/env node
// Load test for the workflow engine. Run it against a LOCAL backend, never the shared live demo.
//
//   node scripts/load-test.mjs --burst 300                 start 300 runs at once, measure how fast they drain
//   node scripts/load-test.mjs --rate 600 --seconds 45     start 600 runs/minute for 45 s, measure latency
//
// Options: --base URL (default http://localhost:8080), --label TEXT, --out FILE (append one JSON line)
// Needs Node 18+, no npm packages, and a backend with the demo accounts (docs/setup.md, "Demo accounts").
//
// Each run has 4 tasks: a -> (b, c) -> d. The tools are in-memory and return at once, so the
// numbers show the engine's own cost (claims, state changes, audit and outbox writes), not tool time.
// Latency is completedAt - createdAt as recorded by the server: queue wait plus processing.

import { appendFileSync } from 'node:fs'
import { parseArgs } from 'node:util'

const { values: opt } = parseArgs({
  options: {
    base: { type: 'string', default: 'http://localhost:8080' },
    burst: { type: 'string' },
    rate: { type: 'string' },
    seconds: { type: 'string', default: '45' },
    label: { type: 'string', default: '' },
    out: { type: 'string' },
  },
})
const base = opt.base.replace(/\/$/, '')
const burst = Number(opt.burst ?? 0)
const rate = Number(opt.rate ?? 0)
if ((burst > 0) === (rate > 0)) {
  console.error('Pass exactly one of --burst N or --rate RUNS_PER_MINUTE')
  process.exit(2)
}
if (!['localhost', '127.0.0.1'].includes(new URL(base).hostname)) {
  console.error('Refusing to load test a remote host.')
  process.exit(2)
}

const TASKS_PER_RUN = 4
const definition = {
  schemaVersion: 1,
  tasks: [
    { id: 'a', type: 'http.mock', params: { endpoint: 'weather', city: 'Chennai' } },
    { id: 'b', type: 'text.transform', params: { operation: 'UPPERCASE', inputFrom: 'a' }, dependsOn: ['a'] },
    { id: 'c', type: 'http.mock', params: { endpoint: 'exchange-rate', from: 'USD', to: 'INR' }, dependsOn: ['a'] },
    { id: 'd', type: 'text.transform', params: { operation: 'UPPERCASE', inputFrom: 'b' }, dependsOn: ['b', 'c'] },
  ],
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms))
let token

async function call(method, path, body) {
  const response = await fetch(base + path, {
    method,
    headers: {
      'Content-Type': 'application/json',
      'X-Workspace-Id': '1',
      ...(token ? { Authorization: `Bearer ${token}` } : {}),
    },
    body: body && JSON.stringify(body),
  })
  const text = await response.text()
  if (!response.ok) throw new Error(`${method} ${path} -> ${response.status} ${text.slice(0, 300)}`)
  return text ? JSON.parse(text) : null
}

/** Runs fn over items with a fixed number of requests in flight. */
async function pooled(items, size, fn) {
  const results = new Array(items.length)
  let next = 0
  await Promise.all(Array.from({ length: size }, async () => {
    while (next < items.length) {
      const i = next++
      results[i] = await fn(items[i])
    }
  }))
  return results
}

/** Tasks queued or running, from the metrics endpoint: much cheaper than polling every run. */
async function openTasks() {
  const text = await (await fetch(`${base}/actuator/prometheus`)).text()
  const gauge = (name) => Number(text.match(new RegExp(`^${name}(?:\\{.*\\})? (\\S+)$`, 'm'))[1])
  return gauge('orchestrix_tasks_ready') + gauge('orchestrix_tasks_running')
}

/** Nearest-rank percentile of a sorted list. */
const percentile = (sorted, p) => sorted[Math.max(0, Math.ceil((p / 100) * sorted.length) - 1)]

token = (await call('POST', '/api/v1/auth/login', {
  email: 'admin@demo.local',
  password: process.env.ORCHESTRIX_DEMO_PASSWORD ?? 'orchestrix-demo',
})).token
if ((await openTasks()) > 0) throw new Error('The queue is not empty; wait for it to drain first')
const workflow = await call('POST', '/api/v1/workflows', { name: `load ${Date.now().toString(36)}`, definition })
await call('POST', `/api/v1/workflows/${workflow.id}/validate`)
await call('POST', `/api/v1/workflows/${workflow.id}/publish`)
const startRun = async () => (await call('POST', `/api/v1/workflows/${workflow.id}/executions`)).id

let ids
if (burst) {
  ids = await pooled(Array.from({ length: burst }), 16, startRun)
} else {
  // Open loop: starts follow the clock and do not wait for earlier runs, so a slow engine
  // builds a visible backlog instead of quietly slowing the test down.
  const total = Math.round((rate * Number(opt.seconds)) / 60)
  const begin = performance.now()
  const pending = []
  for (let i = 0; i < total; i++) {
    const wait = begin + (i * 60000) / rate - performance.now()
    if (wait > 0) await sleep(wait)
    pending.push(startRun())
  }
  ids = await Promise.all(pending)
}

let backlogAtEnd
for (let idle = 0; idle < 2;) {
  const open = await openTasks()
  backlogAtEnd ??= open
  idle = open === 0 ? idle + 1 : 0
  await sleep(500)
}

const runs = await pooled(ids, 8, (id) => call('GET', `/api/v1/executions/${id}`))
const bad = runs.filter((r) => r.status !== 'COMPLETED')
const repeated = runs.flatMap((r) => r.tasks).filter((t) => t.attemptCount !== 1).length
const created = runs.map((r) => Date.parse(r.createdAt)).sort((x, y) => x - y)
const completed = runs.map((r) => Date.parse(r.completedAt)).sort((x, y) => x - y)
const latency = runs.map((r) => Date.parse(r.completedAt) - Date.parse(r.createdAt)).sort((x, y) => x - y)
const spanSeconds = (completed.at(-1) - created[0]) / 1000

const result = {
  label: opt.label,
  mode: burst ? `burst ${burst}` : `${rate}/min for ${opt.seconds}s`,
  runs: runs.length,
  notCompleted: bad.length,
  tasksRunMoreThanOnce: repeated,
  runsPerMinute: Math.round((runs.length / spanSeconds) * 60),
  tasksPerSecond: Math.round((runs.length * TASKS_PER_RUN) / spanSeconds),
  startedOverSeconds: (created.at(-1) - created[0]) / 1000,
  spanSeconds,
  openTasksAfterLastStart: backlogAtEnd,
  latencyMs: { p50: percentile(latency, 50), p95: percentile(latency, 95), p99: percentile(latency, 99), max: latency.at(-1) },
}
console.log(JSON.stringify(result, null, 2))
if (opt.out) appendFileSync(opt.out, `${JSON.stringify(result)}\n`)
process.exit(bad.length ? 1 : 0)
