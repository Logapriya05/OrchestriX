import assert from 'node:assert/strict'
import { test } from 'node:test'
import { canStillChange, poll, POLL_INTERVAL_MS } from '../src/polling.ts'

const run = (status: string, ...tasks: string[]) => ({ status, tasks: tasks.map((task) => ({ status: task })) })

test('regression: a cancelled run is refreshed until its running task has recorded its result', (t) => {
  t.mock.timers.enable({ apis: ['setInterval'] })
  // What the server answers to each request after the cancel: the task needs three more intervals to finish.
  const answers = [run('CANCELLED', 'RUNNING', 'CANCELLED'), run('CANCELLED', 'RUNNING', 'CANCELLED'), run('CANCELLED', 'SUCCEEDED', 'CANCELLED')]
  let shown = run('CANCELLED', 'RUNNING', 'CANCELLED')
  let requests = 0
  let stop: (() => void) | undefined
  // The page's effect: poll while the run shown can still change.
  const update = () => {
    stop?.()
    stop = canStillChange(shown) ? poll(() => { shown = answers[requests++]; update() }) : undefined
  }
  update()

  for (let i = 0; i < 10; i++) t.mock.timers.tick(POLL_INTERVAL_MS)
  assert.equal(shown.tasks[0].status, 'SUCCEEDED')
  assert.equal(requests, 3) // and it stopped asking once nothing could change any more
})

test('a failed or timed-out run also waits for its running task', () => {
  for (const status of ['FAILED', 'TIMED_OUT']) {
    assert.ok(canStillChange(run(status, 'RUNNING', 'FAILED')))
    assert.ok(!canStillChange(run(status, 'SUCCEEDED', 'FAILED', 'CANCELLED')))
  }
})

test('an open run is always refreshed, a completed one is not', () => {
  for (const status of ['PENDING', 'RUNNING', 'WAITING_FOR_APPROVAL']) assert.ok(canStillChange(run(status, 'WAITING_FOR_APPROVAL')))
  assert.ok(!canStillChange(run('COMPLETED', 'SUCCEEDED')))
})
