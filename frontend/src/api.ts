// Types mirror the backend DTOs (WorkflowDtos, ExecutionDtos, ProposalDtos, AuthController).
// Every call sends the bearer token and the selected workspace; the backend re-checks both.

export type Role = 'MEMBER' | 'OPERATOR' | 'ADMIN'

export interface Membership { id: number; name: string; role: Role }
export interface User { id: number; email: string; displayName: string; workspaces: Membership[] }
export interface LoginResponse { token: string; expiresAt: string; user: User }

export interface ValidationError { path: string; code: string; message: string }

export interface WorkflowSummary {
  id: number; name: string; description: string | null; status: string
  latestVersion: number | null; publishedVersion: number | null; createdAt: string; updatedAt: string
}

export interface VersionSummary {
  id: number; versionNumber: number; status: string; schemaVersion: number
  createdAt: string; validatedAt: string | null; publishedAt: string | null
}

export interface Version extends VersionSummary {
  definition: unknown; validationErrors: ValidationError[] | null
}

export interface WorkflowDetail {
  id: number; name: string; description: string | null; status: string; createdBy: number
  createdAt: string; updatedAt: string; versions: VersionSummary[]
}

export interface ValidationResult {
  workflowId: number; versionNumber: number; valid: boolean; versionStatus: string; errors: ValidationError[]
}

export interface Task {
  id: number; taskKey: string; taskType: string; status: string; requiresApproval: boolean
  attemptCount: number; maxAttempts: number; dependsOn: string[]; input: unknown; output: unknown
  errorCategory: string | null; errorMessage: string | null; leaseOwner: string | null
  leaseExpiresAt: string | null; nextAttemptAt: string | null; startedAt: string | null; completedAt: string | null
  attempts: Attempt[]
}

export interface Attempt {
  number: number; worker: string | null; startedAt: string; finishedAt: string | null; outcome: string
  errorCategory: string | null; error: string | null
}

export interface Member { userId: number; email: string; displayName: string; role: Role }

export interface Approval {
  id: number; taskExecutionId: number; taskKey: string; status: string; requestedBy: number
  decidedBy: number | null; decidedAt: string | null; decisionComment: string | null; createdAt: string
  expiresAt: string | null
  /** Why the signed-in user may not approve it; null when they may. */
  refusal: string | null
}

export interface Execution {
  id: number; workflowId: number; workflowName: string; workflowVersionId: number; versionNumber: number
  status: string; requestedBy: number; idempotencyKey: string | null; failureReason: string | null
  createdAt: string; startedAt: string | null; completedAt: string | null; deadlineAt: string | null
  scheduledFor: string | null; tasks: Task[]; approvals: Approval[]
}

export interface ExecutionSummary {
  id: number; workflowId: number; workflowName: string; versionNumber: number; status: string
  requestedBy: number; failureReason: string | null; createdAt: string; completedAt: string | null
  scheduledFor: string | null
}

export interface Schedule {
  id: number; workflowId: number; workflowName: string; cron: string; timezone: string; enabled: boolean
  nextFireAt: string | null; lastFiredAt: string | null; lastError: string | null; createdBy: number; createdAt: string
}

export interface TimelineEntry {
  id: number; at: string; action: string; actorType: string; actorId: number | null; actorLabel: string | null
  resourceType: string; resourceId: number; details: Record<string, unknown> | null
}

export interface AiCall {
  provider: string; model: string; promptVersion: string; inputTokens: number | null; outputTokens: number | null
  latencyMs: number; estimatedCost: number; status: string; errorCategory: string | null
}

export interface Proposal {
  id: number; goal: string; suggestedName: string | null; status: string; workflow: unknown
  validationErrors: ValidationError[] | null; errorCategory: string | null; acceptedWorkflowId: number | null
  requestedBy: number; decidedBy: number | null; decidedAt: string | null; decisionComment: string | null
  createdAt: string; aiCall: AiCall | null
}

export interface Tool {
  name: string; version: number; description: string; requiredRole: Role; requiresApproval: boolean
  timeoutMs: number; idempotent: boolean; parameters: Record<string, string>
}

export interface WorkerNode { workerId: string; slots: number; lastSeenAt: string; alive: boolean }

/** workers = every worker process; the local* fields describe only the node that answered. */
export interface WorkerHealth {
  localWorkerId: string; localWorkerEnabled: boolean; localLastPollAt: string | null; localTasksProcessed: number
  leaseDurationMs: number; workspaceTaskCounts: Record<string, number>; expiredLeases: number
  leaseHolders: { workerId: string; runningTasks: number }[]; localConcurrency: number; localBusySlots: number
  workers: WorkerNode[]
}

/** Error carrying the backend's Problem Details message (and validation errors) when available. */
export class ApiError extends Error {
  readonly status: number
  readonly errors: unknown[]

  constructor(status: number, message: string, errors: unknown[] = []) {
    super(message)
    this.status = status
    this.errors = errors
  }
}

const TOKEN_KEY = 'orchestrix.token'
const WORKSPACE_KEY = 'orchestrix.workspace'

// sessionStorage: the token is gone when the tab closes. It is still readable by scripts on this
// origin, so the app renders all server data as text (React escapes it) and never uses innerHTML.
export const session = {
  token: () => sessionStorage.getItem(TOKEN_KEY),
  workspace: () => Number(sessionStorage.getItem(WORKSPACE_KEY)) || null,
  save(token: string, workspaceId: number) {
    sessionStorage.setItem(TOKEN_KEY, token)
    sessionStorage.setItem(WORKSPACE_KEY, String(workspaceId))
  },
  setWorkspace(workspaceId: number) {
    sessionStorage.setItem(WORKSPACE_KEY, String(workspaceId))
  },
  clear() {
    sessionStorage.removeItem(TOKEN_KEY)
    sessionStorage.removeItem(WORKSPACE_KEY)
  },
}

let onUnauthorized: () => void = () => {}
export function setUnauthorizedHandler(handler: () => void) {
  onUnauthorized = handler
}

async function send(method: string, path: string, body?: unknown, extraHeaders: Record<string, string> = {}): Promise<Response> {
  const headers: Record<string, string> = { Accept: 'application/json', ...extraHeaders }
  const token = session.token()
  if (token) headers.Authorization = `Bearer ${token}`
  const workspace = session.workspace()
  if (workspace) headers['X-Workspace-Id'] = String(workspace)
  if (body !== undefined) headers['Content-Type'] = 'application/json'

  let response: Response
  try {
    response = await fetch(path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) })
  } catch {
    throw new ApiError(0, 'Cannot reach the OrchestriX API. Is the backend running on port 8080?')
  }
  // A late answer to a request of the session before must not end the one that began since then.
  if (response.status === 401 && path !== '/api/v1/auth/login' && session.token() === token) {
    onUnauthorized()
  }
  if (!response.ok) {
    let message = `Request failed (${response.status})`
    let errors: unknown[] = []
    try {
      const problem = await response.json()
      if (problem?.detail) message = problem.detail
      if (Array.isArray(problem?.errors)) errors = problem.errors
    } catch {
      // body was not JSON; keep the generic message
    }
    throw new ApiError(response.status, message, errors)
  }
  return response
}

async function request<T>(method: string, path: string, body?: unknown, extraHeaders: Record<string, string> = {}): Promise<T> {
  const response = await send(method, path, body, extraHeaders)
  if (response.status === 204) return undefined as T
  const text = await response.text()
  return (text ? JSON.parse(text) : undefined) as T
}

/** A page of a list: the body holds the items, the X-Total-Count header how many there are in total. */
async function requestPage<T>(path: string, page: number, size: number): Promise<{ items: T[]; total: number }> {
  const response = await send('GET', `${path}?page=${page}&size=${size}`)
  return { items: await response.json(), total: Number(response.headers.get('X-Total-Count')) }
}

export const api = {
  login: (email: string, password: string) => request<LoginResponse>('POST', '/api/v1/auth/login', { email, password }),
  /** Ends the session on the server. Signing out goes on without an answer: the token then expires on its own. */
  logout: () => request<void>('POST', '/api/v1/auth/logout').catch(() => {}),
  authOptions: () => request<{ selfService: boolean; demoAccountsEnabled: boolean }>('GET', '/api/v1/auth/options'),
  register: (email: string, password: string, displayName: string) =>
    request<void>('POST', '/api/v1/auth/register', { email, password, displayName }),
  createWorkspace: (name: string) => request<{ id: number }>('POST', '/api/v1/workspaces', { name }),
  members: () => request<Member[]>('GET', '/api/v1/members'),
  addMember: (email: string, role: Role) => request<void>('POST', '/api/v1/members', { email, role }),
  changeRole: (userId: number, role: Role) => request<void>('PATCH', `/api/v1/members/${userId}`, { role }),
  removeMember: (userId: number) => request<void>('DELETE', `/api/v1/members/${userId}`),
  me: () => request<User>('GET', '/api/v1/me'),
  tools: () => request<Tool[]>('GET', '/api/v1/tools'),

  /** Every workflow, for the schedule form's dropdown. */
  workflows: () => request<WorkflowSummary[]>('GET', '/api/v1/workflows'),
  workflowsPage: (page: number, size: number) => requestPage<WorkflowSummary>('/api/v1/workflows', page, size),
  workflow: (id: number) => request<WorkflowDetail>('GET', `/api/v1/workflows/${id}`),
  createWorkflow: (name: string, description: string, definition: unknown) =>
    request<WorkflowDetail>('POST', '/api/v1/workflows', { name, description: description || null, definition }),
  version: (id: number, version: number) => request<Version>('GET', `/api/v1/workflows/${id}/versions/${version}`),
  addVersion: (id: number, definition: unknown) => request<Version>('POST', `/api/v1/workflows/${id}/versions`, { definition }),
  validate: (id: number, version: number) => request<ValidationResult>('POST', `/api/v1/workflows/${id}/validate?version=${version}`),
  publish: (id: number, version: number) => request<Version>('POST', `/api/v1/workflows/${id}/publish?version=${version}`),

  startExecution: (workflowId: number, idempotencyKey: string) =>
    request<Execution>('POST', `/api/v1/workflows/${workflowId}/executions`, undefined, { 'Idempotency-Key': idempotencyKey }),
  executionsFor: (workflowId: number) => request<ExecutionSummary[]>('GET', `/api/v1/workflows/${workflowId}/executions`),
  execution: (id: number) => request<Execution>('GET', `/api/v1/executions/${id}`),
  timeline: (id: number) => request<TimelineEntry[]>('GET', `/api/v1/executions/${id}/timeline`),
  cancel: (id: number) => request<Execution>('POST', `/api/v1/executions/${id}/cancel`),
  retry: (id: number) => request<Execution>('POST', `/api/v1/executions/${id}/retry`),
  approve: (approvalId: number, comment: string) => request<void>('POST', `/api/v1/approvals/${approvalId}/approve`, { comment: comment || null }),
  reject: (approvalId: number, comment: string) => request<void>('POST', `/api/v1/approvals/${approvalId}/reject`, { comment: comment || null }),

  schedules: () => request<Schedule[]>('GET', '/api/v1/schedules'),
  createSchedule: (workflowId: number, cron: string, timezone: string) =>
    request<Schedule>('POST', '/api/v1/schedules', { workflowId, cron, timezone }),
  setScheduleEnabled: (id: number, enabled: boolean) => request<Schedule>('PATCH', `/api/v1/schedules/${id}`, { enabled }),
  deleteSchedule: (id: number) => request<void>('DELETE', `/api/v1/schedules/${id}`),

  proposals: () => request<Proposal[]>('GET', '/api/v1/workflow-proposals'),
  propose: (goal: string) => request<Proposal>('POST', '/api/v1/workflow-proposals', { goal }),
  acceptProposal: (id: number, name: string) => request<Proposal>('POST', `/api/v1/workflow-proposals/${id}/accept`, { name: name || null }),
  rejectProposal: (id: number, comment: string) => request<Proposal>('POST', `/api/v1/workflow-proposals/${id}/reject`, { comment: comment || null }),

  failedExecutions: () => request<ExecutionSummary[]>('GET', '/api/v1/admin/executions/failed'),
  workerHealth: () => request<WorkerHealth>('GET', '/api/v1/admin/workers/health'),
}

export function errorText(error: unknown): string {
  return error instanceof Error ? error.message : String(error)
}

export function formatTime(value: string | null): string {
  return value ? new Date(value).toLocaleString() : '—'
}
