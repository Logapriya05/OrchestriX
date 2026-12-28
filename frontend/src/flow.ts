// The run page's flow picture, without any drawing: what each task is doing now, what comes next, and where
// each box and arrow goes. Plain functions, so test/flow.test.ts can check them without a browser.

import type { Execution, Task } from './api.ts'

export type FlowTask = Pick<Task, 'taskKey' | 'status' | 'dependsOn' | 'requiresApproval' | 'attemptCount' | 'maxAttempts' | 'nextAttemptAt'>
export type FlowRun = Pick<Execution, 'status'> & { tasks: FlowTask[] }

/** NOW = being worked on or waiting for a person or a retry. NEXT = can start once the current step is done. */
export type Phase = 'DONE' | 'NOW' | 'NEXT' | 'LATER' | 'FAILED' | 'CANCELLED'

const IN_PROGRESS = new Set(['RUNNING', 'WAITING_FOR_APPROVAL', 'RETRY_WAIT'])

/**
 * Follows the rule in ExecutionEngine.advance: a BLOCKED task starts only when all its dependencies have SUCCEEDED.
 * So it is next when everything it still waits for is already in progress, and later otherwise.
 */
export function phases(tasks: FlowTask[]): Map<string, Phase> {
  const statusOf = new Map(tasks.map((t) => [t.taskKey, t.status]))
  return new Map(tasks.map((t) => [t.taskKey, phaseOf(t, statusOf)]))
}

function phaseOf(task: FlowTask, statusOf: Map<string, string>): Phase {
  if (task.status === 'SUCCEEDED') return 'DONE'
  if (task.status === 'FAILED' || task.status === 'TIMED_OUT') return 'FAILED'
  if (task.status === 'CANCELLED') return 'CANCELLED'
  if (IN_PROGRESS.has(task.status)) return 'NOW'
  if (task.status === 'READY') return 'NEXT'
  const waitingFor = task.dependsOn.map((key) => statusOf.get(key) ?? '').filter((status) => status !== 'SUCCEEDED')
  return waitingFor.every((status) => IN_PROGRESS.has(status)) ? 'NEXT' : 'LATER'
}

const RUN_OVER: Record<string, string> = {
  COMPLETED: 'The run is complete.', FAILED: 'The run failed.', CANCELLED: 'The run was cancelled.', TIMED_OUT: 'The run timed out.',
}

/** The picture in words: one sentence for what is happening and one for what follows. */
export function describe(run: FlowRun): { now: string; next: string } {
  const phase = phases(run.tasks)
  const inPhase = (p: Phase) => run.tasks.filter((t) => phase.get(t.taskKey) === p)
  const withStatus = (status: string) => names(run.tasks.filter((t) => t.status === status))
  const running = withStatus('RUNNING')

  const over = RUN_OVER[run.status]
  if (over) {
    const failed = names(inPhase('FAILED'))
    const cancelled = names(inPhase('CANCELLED'))
    return {
      now: [over, failed && `Did not succeed: ${failed}.`, running && `Still finishing: ${running}.`].filter(Boolean).join(' '),
      next: cancelled ? `Nothing new starts. Cancelled: ${cancelled}.` : 'Nothing is left to start.',
    }
  }

  const approval = withStatus('WAITING_FOR_APPROVAL')
  const retrying = withStatus('RETRY_WAIT')
  const now = [running && `Running ${running}.`, approval && `Waiting for approval of ${approval}.`,
    retrying && `Waiting to retry ${retrying}.`].filter(Boolean).join(' ')
  const queued = withStatus('READY')
  const blocked = names(inPhase('NEXT').filter((t) => t.status !== 'READY'))
  const next = [queued && `${queued}, as soon as a worker is free.`, approval && `${approval}, once approved.`, blocked && `${blocked}, once the current work succeeds.`]
    .filter(Boolean).join(' Then ')
  return { now: now || 'Waiting for a worker.', next: next || 'Nothing after this.' }
}

function names(tasks: FlowTask[]) {
  return tasks.map((t) => t.taskKey).join(', ')
}

// --- layout ------------------------------------------------------------------------------------

export const BOX = { width: 184, height: 84 }
const COLUMN_GAP = 56
const ROW_GAP = 16
const LANE_HEIGHT = 12

export interface Box { taskKey: string; x: number; y: number }
/** One piece of an arrow. An arrow that passes a column has several; only the last one has the arrowhead. */
export interface Line { from: string; to: string | null; x1: number; y1: number; x2: number; y2: number }
export interface Layout { width: number; height: number; boxes: Box[]; lines: Line[] }

/** A place in a column: a task's box, or a lane that lets an arrow pass the column without crossing a box. */
interface Slot { id: string; task: string; isLane: boolean; inputs: string[] }

/**
 * Columns from left to right: a task stands one column after its last dependency. An arrow to a later column gets
 * its own lane in each column between, shared by all arrows from the same task.
 */
export function layout(tasks: FlowTask[]): Layout {
  const columns = orderSlots(buildColumns(tasks))
  const heightOf = (slot: Slot) => (slot.isLane ? LANE_HEIGHT : BOX.height)
  const columnHeight = (slots: Slot[]) => slots.reduce((sum, s) => sum + heightOf(s) + ROW_GAP, -ROW_GAP)
  const height = Math.max(0, ...columns.map(columnHeight))

  const boxes: Box[] = []
  const lines: Line[] = []
  const middleOf = new Map<string, number>()
  columns.forEach((slots, column) => {
    const x = column * (BOX.width + COLUMN_GAP)
    let y = (height - columnHeight(slots)) / 2
    for (const slot of slots) {
      const middle = y + heightOf(slot) / 2
      middleOf.set(slot.id, middle)
      for (const input of slot.inputs) {
        lines.push({ from: taskOf(input), to: slot.isLane ? null : slot.task, x1: x - COLUMN_GAP, y1: middleOf.get(input)!, x2: x, y2: middle })
      }
      if (slot.isLane) lines.push({ from: slot.task, to: null, x1: x, y1: middle, x2: x + BOX.width, y2: middle })
      else boxes.push({ taskKey: slot.task, x, y })
      y += heightOf(slot) + ROW_GAP
    }
  })
  return { width: Math.max(0, columns.length * (BOX.width + COLUMN_GAP) - COLUMN_GAP), height, boxes, lines }
}

const slotId = (task: string, column: number) => `${column}:${task}`
const taskOf = (id: string) => id.slice(id.indexOf(':') + 1)

function buildColumns(tasks: FlowTask[]): Slot[][] {
  const byKey = new Map(tasks.map((t) => [t.taskKey, t]))
  const columnOf = new Map<string, number>()
  const place = (task: FlowTask): number => {
    const known = columnOf.get(task.taskKey)
    if (known !== undefined) return known
    // The backend refuses workflows with cycles, so this always ends.
    const column = Math.max(-1, ...task.dependsOn.map((key) => place(byKey.get(key)!))) + 1
    columnOf.set(task.taskKey, column)
    return column
  }
  tasks.forEach(place)

  const columns: Slot[][] = Array.from({ length: Math.max(-1, ...columnOf.values()) + 1 }, () => [])
  const lanes = new Set<string>()
  for (const task of tasks) {
    const column = columnOf.get(task.taskKey)!
    for (const key of task.dependsOn) {
      for (let c = columnOf.get(key)! + 1; c < column; c++) {
        const id = slotId(key, c)
        if (lanes.has(id)) continue
        lanes.add(id)
        columns[c].push({ id, task: key, isLane: true, inputs: [slotId(key, c - 1)] })
      }
    }
    columns[column].push({ id: slotId(task.taskKey, column), task: task.taskKey, isLane: false,
      inputs: task.dependsOn.map((key) => slotId(key, column - 1)) })
  }
  return columns
}

/**
 * Fewer crossing arrows: sort each column by the average position of its neighbours, a few times in both directions,
 * and keep the best order seen. This is the usual heuristic; finding the true minimum is NP-hard.
 */
function orderSlots(columns: Slot[][]): Slot[][] {
  const outputs = new Map<string, string[]>()
  for (const slot of columns.flat()) {
    for (const input of slot.inputs) outputs.set(input, [...(outputs.get(input) ?? []), slot.id])
  }
  let best = columns
  let current = columns
  for (let round = 0; round < 8 && crossings(best) > 0; round++) {
    const forward = round % 2 === 0
    const next = [...current]
    for (let i = 1; i < next.length; i++) {
      const c = forward ? i : next.length - 1 - i
      const position = new Map(next[forward ? c - 1 : c + 1].map((s, index) => [s.id, index]))
      const own = new Map(next[c].map((s, index) => [s.id, index]))
      const weight = (slot: Slot) => {
        const neighbours = forward ? slot.inputs : outputs.get(slot.id) ?? []
        if (neighbours.length === 0) return own.get(slot.id)!
        return neighbours.reduce((sum, id) => sum + position.get(id)!, 0) / neighbours.length
      }
      next[c] = [...next[c]].sort((a, b) => weight(a) - weight(b))
    }
    current = next
    if (crossings(current) < crossings(best)) best = current
  }
  return best
}

function crossings(columns: Slot[][]): number {
  let count = 0
  for (let c = 1; c < columns.length; c++) {
    const position = new Map(columns[c - 1].map((s, index) => [s.id, index]))
    const arrows = columns[c].flatMap((slot, to) => slot.inputs.map((id) => ({ from: position.get(id)!, to })))
    arrows.forEach((a, i) => arrows.slice(i + 1).forEach((b) => {
      if ((a.from - b.from) * (a.to - b.to) < 0) count++
    }))
  }
  return count
}
