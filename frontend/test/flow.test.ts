import assert from 'node:assert/strict'
import { test } from 'node:test'
import { BOX, describe, layout, phases, type FlowTask } from '../src/flow.ts'

function task(taskKey: string, status: string, dependsOn: string[] = []): FlowTask {
  return { taskKey, status, dependsOn, requiresApproval: false, attemptCount: 0, maxAttempts: 3, nextAttemptAt: null }
}

/** The "Weather alert" sample: notify needs shout (which needs fetch) and flaky. */
function weather(fetch: string, shout: string, flaky: string, notify: string) {
  return [task('fetch', fetch), task('shout', shout, ['fetch']), task('flaky', flaky), task('notify', notify, ['shout', 'flaky'])]
}

const phaseList = (tasks: FlowTask[]) => [...phases(tasks).values()]

test('only a task whose unfinished dependencies are all in progress is next', () => {
  assert.deepEqual(phaseList(weather('RUNNING', 'BLOCKED', 'RUNNING', 'BLOCKED')), ['RUNNING', 'NEXT', 'RUNNING', 'LATER'])
  assert.deepEqual(phaseList(weather('SUCCEEDED', 'SUCCEEDED', 'RETRY_WAIT', 'BLOCKED')), ['DONE', 'DONE', 'WAITING', 'NEXT'])
})

test('a queued task is next, and what depends on it is later', () => {
  assert.deepEqual(phaseList(weather('READY', 'BLOCKED', 'READY', 'BLOCKED')), ['NEXT', 'LATER', 'NEXT', 'LATER'])
})

test('failed, timed out and cancelled tasks are neither in progress nor next', () => {
  assert.deepEqual(phaseList(weather('SUCCEEDED', 'TIMED_OUT', 'FAILED', 'CANCELLED')), ['DONE', 'FAILED', 'FAILED', 'CANCELLED'])
})

test('the summary names what runs now and what follows', () => {
  assert.deepEqual(describe({ status: 'RUNNING', tasks: weather('SUCCEEDED', 'RUNNING', 'RETRY_WAIT', 'BLOCKED') }),
    { now: 'Running shout. Waiting to retry flaky.', next: 'notify (after shout and flaky)' })
  assert.deepEqual(describe({ status: 'RUNNING', tasks: weather('READY', 'BLOCKED', 'READY', 'BLOCKED') }),
    { now: 'Waiting for a worker.', next: 'fetch (waiting for a worker), flaky (waiting for a worker)' })
  assert.deepEqual(describe({ status: 'WAITING_FOR_APPROVAL', tasks: weather('SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'WAITING_FOR_APPROVAL') }),
    { now: 'Waiting for approval to run notify.', next: 'Nothing after this.' })
  assert.deepEqual(describe({ status: 'RUNNING', tasks: weather('SUCCEEDED', 'WAITING_FOR_APPROVAL', 'RUNNING', 'BLOCKED') }),
    { now: 'Running flaky. Waiting for approval to run shout.', next: 'notify (after shout and flaky)' })
  assert.deepEqual(describe({ status: 'RUNNING', tasks: weather('SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'RUNNING') }),
    { now: 'Running notify.', next: 'Nothing after this.' })
})

test('a stopped run never promises a next step, and says when a task is still finishing', () => {
  assert.deepEqual(describe({ status: 'CANCELLED', tasks: weather('RUNNING', 'CANCELLED', 'SUCCEEDED', 'CANCELLED') }),
    { now: 'The run was cancelled. Still finishing: fetch.', next: 'Nothing new starts. Cancelled: shout, notify.' })
  assert.deepEqual(describe({ status: 'FAILED', tasks: weather('SUCCEEDED', 'SUCCEEDED', 'FAILED', 'CANCELLED') }),
    { now: 'The run failed. Did not succeed: flaky.', next: 'Nothing new starts. Cancelled: notify.' })
  assert.deepEqual(describe({ status: 'COMPLETED', tasks: weather('SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED', 'SUCCEEDED') }),
    { now: 'The run is complete.', next: 'Nothing is left to start.' })
})

test('every task stands to the right of all its dependencies', () => {
  const tasks = weather('BLOCKED', 'BLOCKED', 'BLOCKED', 'BLOCKED')
  const x = new Map(layout(tasks).boxes.map((b) => [b.taskKey, b.x]))
  for (const t of tasks) for (const dep of t.dependsOn) assert.ok(x.get(dep)! < x.get(t.taskKey)!, `${dep} before ${t.taskKey}`)
  assert.equal(x.get('fetch'), x.get('flaky'))
})

test('a straight chain is one row, and crossed pairs are untangled', () => {
  const chain = layout([task('a', 'READY'), task('b', 'BLOCKED', ['a']), task('c', 'BLOCKED', ['b'])])
  assert.deepEqual(chain.boxes.map((b) => b.y), [0, 0, 0])
  // Drawn in the given order, a-d and b-c would cross.
  const pairs = layout([task('a', 'READY'), task('b', 'READY'), task('c', 'BLOCKED', ['b']), task('d', 'BLOCKED', ['a'])])
  assert.ok(pairs.lines.every((l) => l.y1 === l.y2))
})

test('the main path is a straight line, and arrows that skip a task do not cross', () => {
  const { boxes, lines } = layout([task('load', 'READY'), task('bank', 'READY'), task('totals', 'BLOCKED', ['load']),
    task('send', 'BLOCKED', ['totals', 'bank']), task('archive', 'BLOCKED', ['send', 'load'])])
  const y = new Map(boxes.map((b) => [b.taskKey, b.y]))
  assert.equal(new Set(['load', 'totals', 'send', 'archive'].map((key) => y.get(key))).size, 1)
  for (const a of lines) {
    for (const b of lines) assert.ok(a.x1 !== b.x1 || (a.y1 - b.y1) * (a.y2 - b.y2) >= 0, `${a.from} crosses ${b.from}`)
  }
})

test('the largest allowed workflows: no overlap, no arrow through a box, every dependency has one arrow', () => {
  for (let seed = 1; seed <= 200; seed++) {
    const tasks = randomWorkflow(seed)
    const { boxes, lines, width, height } = layout(tasks)
    assert.equal(boxes.length, tasks.length)
    for (const a of boxes) {
      assert.ok(a.x >= 0 && a.y >= 0 && a.x + BOX.width <= width && a.y + BOX.height <= height, `seed ${seed}: ${a.taskKey} outside`)
      for (const b of boxes) {
        assert.ok(a === b || a.x !== b.x || Math.abs(a.y - b.y) >= BOX.height, `seed ${seed}: ${a.taskKey} overlaps ${b.taskKey}`)
      }
      // Lines between columns stay in the gap. A line across a column is a lane and has to miss its boxes.
      for (const lane of lines.filter((l) => l.x1 === a.x && l.x2 === a.x + BOX.width)) {
        assert.ok(lane.y1 < a.y || lane.y1 > a.y + BOX.height, `seed ${seed}: an arrow crosses ${a.taskKey}`)
      }
    }
    const arrows = lines.filter((l) => l.to).map((l) => `${l.from}>${l.to}`).sort()
    assert.deepEqual(arrows, tasks.flatMap((t) => t.dependsOn.map((d) => `${d}>${t.taskKey}`)).sort())
    // Every piece starts where a box or another piece of the same task's arrow ends.
    for (const l of lines) {
      const source = boxes.find((b) => b.taskKey === l.from)!
      const joins = (l.x1 === source.x + BOX.width && l.y1 === source.y + BOX.height / 2)
        || lines.some((p) => p.from === l.from && p.x2 === l.x1 && p.y2 === l.y1)
      assert.ok(joins, `seed ${seed}: loose arrow from ${l.from}`)
    }
  }
})

/** 25 tasks, at most 10 in a chain (the limits in WorkflowValidator), with a repeatable random shape. */
function randomWorkflow(seed: number): FlowTask[] {
  let state = seed
  const random = () => (state = (state * 48271) % 2147483647) / 2147483647
  const depth: number[] = []
  return Array.from({ length: 25 }, (_, i) => {
    const deps = depth.flatMap((d, j) => (d < 10 && random() < 0.15 ? [j] : []))
    depth.push(Math.max(0, ...deps.map((j) => depth[j])) + 1)
    return task(`t${i}`, 'BLOCKED', deps.map((j) => `t${j}`))
  })
}
