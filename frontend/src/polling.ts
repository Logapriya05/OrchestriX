// When the run page asks the server again, and when it stops. No React here, so test/polling.test.ts can check it.

import type { Execution, Task } from './api.ts'

export const TERMINAL = new Set(['COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT'])
export const POLL_INTERVAL_MS = 1500

/**
 * A run that is over can still have a running task: cancelling, failing or timing out does not interrupt it, and it
 * records its own result when it finishes (ExecutionEngine.cancel and stopExecution).
 */
export function canStillChange(run: Pick<Execution, 'status'> & { tasks: Pick<Task, 'status'>[] }): boolean {
  return !TERMINAL.has(run.status) || run.tasks.some((t) => t.status === 'RUNNING')
}

/** Calls refresh at a fixed interval until the returned function is called. */
export function poll(refresh: () => void): () => void {
  const timer = setInterval(refresh, POLL_INTERVAL_MS)
  return () => clearInterval(timer)
}
