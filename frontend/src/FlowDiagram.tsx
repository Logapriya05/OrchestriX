import { useMemo } from 'react'
import type { Execution, Task } from './api.ts'
import { BOX, curve, describe, layout, phases, type Line, type Phase } from './flow.ts'

/** The run as a picture: every task as a box, every dependency as an arrow, and what happens now and next. View only. */
export function FlowDiagram({ execution }: { execution: Execution }) {
  const { tasks } = execution
  // The layout depends only on task keys and dependencies, and those are fixed once a run exists, so the run's id is
  // enough and the boxes keep their places while polling. The backend guarantees it: ExecutionEngine.create is the only
  // code that adds tasks and dependencies, task_key is not updatable (TaskExecution), a run keeps its workflow version,
  // a retry only resets statuses, and RetentionJob deletes whole runs. The database itself has no rule against a manual
  // change. If a feature ever edits a run's tasks, this dependency has to change too.
  const { width, height, boxes, lines } = useMemo(() => layout(tasks), [execution.id]) // oxlint-disable-line react-hooks/exhaustive-deps
  const phase = phases(tasks)
  const byKey = new Map(tasks.map((t) => [t.taskKey, t]))
  const { now, next } = describe(execution)
  const done = tasks.filter((t) => t.status === 'SUCCEEDED').length

  return (
    <div className="card stack">
      <div className="row between"><h3>Flow</h3><span className="muted">{done} of {tasks.length} tasks done</span></div>
      <dl className="flow-summary" role="status">
        <dt>Now</dt><dd><strong>{now}</strong></dd>
        <dt>Next</dt><dd>{next}</dd>
      </dl>
      <div className="scroll" tabIndex={0} role="region" aria-label="Flow of tasks">
        <div className="flow" style={{ width, height }}>
          <svg width={width} height={height} aria-hidden="true">
            {lines.map((line, i) => <Arrow key={i} line={line} phase={phase.get(line.from)!} />)}
          </svg>
          <ul>
            {boxes.map((box) => {
              const task = byKey.get(box.taskKey)!
              return (
                <li key={box.taskKey} className={`flow-box ${phase.get(box.taskKey)!.toLowerCase()}`}
                    style={{ left: box.x, top: box.y, width: BOX.width, height: BOX.height }}>
                  <span className="flow-label">{task.status === 'RUNNING' && <i className="spinner" />}{label(task, phase.get(box.taskKey)!)}</span>
                  <strong title={task.taskKey}>{task.taskKey}</strong>
                  <span className="flow-note">{note(task)}</span>
                </li>
              )
            })}
          </ul>
        </div>
      </div>
    </div>
  )
}

/** Coloured by the task it leaves: green once that task succeeded, moving while it runs, amber while it waits. */
function Arrow({ line, phase }: { line: Line; phase: Phase }) {
  const { x2, y2, to } = line
  const [start, control1, control2, end] = curve(line).map((p) => `${p.x} ${p.y}`)
  const head = curve(line)[3].x - 1
  const state = phase === 'DONE' || phase === 'RUNNING' || phase === 'WAITING' ? phase.toLowerCase() : 'idle'
  return (
    <g className={`flow-arrow ${state}`}>
      <path d={`M${start} C${control1} ${control2} ${end}`} />
      {to && <polygon points={`${head},${y2 - 5} ${x2 - 1},${y2} ${head},${y2 + 5}`} />}
    </g>
  )
}

function label(task: Task, phase: Phase): string {
  switch (task.status) {
    case 'SUCCEEDED': return '✓ Done'
    case 'RUNNING': return 'Running now'
    case 'WAITING_FOR_APPROVAL': return '! Needs approval'
    case 'RETRY_WAIT': return '↻ Will retry'
    case 'READY': return '→ Next, in queue'
    case 'FAILED': return '✕ Failed'
    case 'TIMED_OUT': return '✕ Timed out'
    case 'CANCELLED': return '– Cancelled'
    default: return phase === 'NEXT' ? '→ Next' : 'Later'
  }
}

function note(task: Task): string {
  if (task.status === 'RETRY_WAIT' && task.nextAttemptAt) {
    return `Try ${task.attemptCount + 1} of ${task.maxAttempts} at ${new Date(task.nextAttemptAt).toLocaleTimeString()}`
  }
  if (task.status === 'BLOCKED' && task.requiresApproval) return 'Asks for approval first'
  if (task.attemptCount > 0) return `Try ${task.attemptCount} of ${task.maxAttempts}`
  return task.taskType
}
