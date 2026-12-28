import assert from 'node:assert/strict'
import { test } from 'node:test'
import { BOX, curve, describe, layout, phases, type FlowTask, type Line, type Point } from '../src/flow.ts'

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

test('two sample workflows: the main path is straight and no two drawn arrows cross', () => {
  const samples: [FlowTask[], string[]][] = [
    [weather('READY', 'BLOCKED', 'READY', 'BLOCKED'), ['fetch', 'shout', 'notify']],
    [[task('load', 'READY'), task('bank', 'READY'), task('totals', 'BLOCKED', ['load']),
      task('send', 'BLOCKED', ['totals', 'bank']), task('archive', 'BLOCKED', ['send', 'load'])], ['load', 'totals', 'send', 'archive']],
  ]
  for (const [tasks, mainPath] of samples) {
    const { boxes, lines } = layout(tasks)
    const y = new Map(boxes.map((b) => [b.taskKey, b.y]))
    assert.equal(new Set(mainPath.map((key) => y.get(key))).size, 1)
    lines.forEach((a, i) => lines.slice(i + 1).forEach((b) => assert.ok(!cross(a, b), `${a.from} crosses ${b.from}`)))
  }
})

test('the crossing check itself finds a crossing, and allows arrows that share an end', () => {
  const line = (from: string, y1: number, y2: number): Line => ({ from, to: 'x', x1: 0, y1, x2: 56, y2 })
  assert.ok(cross(line('a', 0, 100), line('b', 100, 0)))
  assert.ok(!cross(line('a', 0, 100), line('b', 0, 50)))
  assert.ok(!cross(line('a', 0, 100), line('b', 50, 100)))
})

// Arrows may cross each other here: some workflows cannot be drawn without it, and the layout only tries to reduce it.
test('200 random workflows of 25 tasks: no box overlaps, no drawn arrow enters a box, every dependency has one arrow', () => {
  for (let seed = 1; seed <= 200; seed++) {
    const tasks = randomWorkflow(seed)
    const { boxes, lines, width, height } = layout(tasks)
    assert.equal(boxes.length, tasks.length)
    const drawn = lines.map((l) => ({ from: l.from, points: sample(l) }))
    for (const a of boxes) {
      assert.ok(a.x >= 0 && a.y >= 0 && a.x + BOX.width <= width && a.y + BOX.height <= height, `seed ${seed}: ${a.taskKey} outside`)
      for (const b of boxes) {
        assert.ok(a === b || a.x !== b.x || Math.abs(a.y - b.y) >= BOX.height, `seed ${seed}: ${a.taskKey} overlaps ${b.taskKey}`)
      }
      for (const { from, points } of drawn) {
        assert.ok(!points.some((p) => p.x > a.x && p.x < a.x + BOX.width && p.y > a.y && p.y < a.y + BOX.height),
          `seed ${seed}: an arrow from ${from} enters ${a.taskKey}`)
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

/** The point at t (0 to 1) on the curve that is drawn. */
function pointAt(line: Line, t: number): Point {
  const [a, b, c, d] = curve(line)
  const at = (k: 'x' | 'y') => (1 - t) ** 3 * a[k] + 3 * (1 - t) ** 2 * t * b[k] + 3 * (1 - t) * t ** 2 * c[k] + t ** 3 * d[k]
  return { x: at('x'), y: at('y') }
}

/** 65 points along the curve, about 1 px apart in a gap and 4 px in a lane. */
function sample(line: Line): Point[] {
  return Array.from({ length: 65 }, (_, i) => pointAt(line, i / 64))
}

/**
 * Whether two drawn arrows pass through each other: one is above the other at one x and below it at another. Every curve
 * runs left to right, so each x has one height. Meeting at a shared start or end does not count.
 */
function cross(a: Line, b: Line): boolean {
  const from = Math.max(a.x1, b.x1)
  const to = Math.min(curve(a)[3].x, curve(b)[3].x)
  if (to <= from) return false
  const differences = Array.from({ length: 101 }, (_, i) => from + ((to - from) * i) / 100).map((x) => heightAt(a, x) - heightAt(b, x))
  return differences.some((d) => d > 0.001) && differences.some((d) => d < -0.001)
}

function heightAt(line: Line, x: number): number {
  let low = 0
  let high = 1
  for (let i = 0; i < 40; i++) {
    const middle = (low + high) / 2
    if (pointAt(line, middle).x < x) low = middle
    else high = middle
  }
  return pointAt(line, high).y
}
