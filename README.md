# OrchestriX

A durable, bounded workflow engine. Users define workflows as a DAG of allowlisted tasks, version
and validate them, then run them on a PostgreSQL-backed worker that survives crashes through
leases and retries. An AI gateway can **propose** a workflow from a plain-English goal, but the
proposal goes through the same validation as a hand-written one and becomes a draft that a person
must publish and run. The AI never executes anything.

Portfolio focus: backend correctness (state machines, atomic claims, idempotency, authorization),
not visual complexity.

![Execution view](docs/screenshots/execution-completed.png)

## What it does

| Area | Implemented |
|---|---|
| Identity | JWT login (BCrypt passwords), workspace membership with MEMBER / OPERATOR / ADMIN roles, checked from the DB on every request |
| Workflows | Create, list, get; immutable versions (DRAFT → VALIDATED → PUBLISHED → ARCHIVED); one published version per workflow (DB-enforced) |
| Validation | Strict JSON schema, unique ids, allowlisted task types, per-tool parameter schemas, dependency references, cycle detection (Kahn), max 25 tasks / depth 10, role check per tool |
| Execution | Deterministic scheduler, `SELECT … FOR UPDATE SKIP LOCKED` task claims with leases, data passing between tasks (`inputFrom`), output size limit |
| Failure handling | Retryable vs permanent errors, bounded exponential backoff with jitter, lease-expiry recovery, stale-result fencing, cooperative cancel, operator retry |
| Approvals | Tool-level (`notify.mock`) or task-level approval gates; approve/reject API and UI |
| Audit | Every transition writes an audit row and an outbox row in the same transaction; per-execution timeline API |
| AI | Provider-neutral `AiGateway`, deterministic fake provider, versioned prompt, call log (model, tokens, latency, outcome), proposal review (accept as draft / reject) |
| UI | React + TypeScript: workflows, versions, live run view with tasks / approvals / timeline, AI proposals, operations page |

Tools available to workflows (the whole allowlist): `text.transform`, `math.arithmetic`,
`http.mock` (named fake endpoints only, no URLs), `notify.mock` (simulated, always needs approval).

## Architecture

Modular monolith (`com.orchestrix.*`): `identity`, `workflow`, `execution`, `tool`, `ai`, `audit`.
The worker runs in the same process on a timer and can be disabled per node. See
[docs/architecture.md](docs/architecture.md) and [DECISIONS.md](DECISIONS.md).

```
React (Vite) ──/api──> Spring Boot API ──> WorkflowService / ExecutionEngine / ProposalService
                                  │                    │
                                  │            PostgreSQL (state, audit, outbox)
                                  │                    ▲
                                  └── TaskWorker ──────┘ claim → run tool (no tx) → complete
                                      LeaseRecoveryJob ─ reschedules tasks whose lease expired
```

## Stack

Java 21, Spring Boot 3.5 (Web, Data JPA, Validation, Security + OAuth2 Resource Server for JWT,
Actuator), PostgreSQL 16, Flyway, Maven wrapper. React 19 + TypeScript + Vite. GitHub Actions CI.
No Kafka, Redis or vector DB in the MVP (see DECISIONS.md for why).

## Run it locally

Prerequisites: Docker Desktop, JDK 21, Node 20+.

```bash
cp .env.example .env                 # then set ORCHESTRIX_JWT_SECRET to a long random string
docker compose up -d db              # PostgreSQL only (256 MB limit)

cd backend
./mvnw spring-boot:run               # Windows: mvnw.cmd spring-boot:run   -> http://localhost:8080

cd ../frontend
npm install
npm run dev                          # -> http://localhost:5173
```

The backend reads its settings from environment variables; `.env` is only read by Docker
Compose. Either export the variables in your shell or rely on the defaults in
`backend/src/main/resources/application.yml` (which match the compose defaults).

Sign in with a demo account (password `orchestrix-demo`): `admin@demo.local` (ADMIN),
`member@demo.local` (MEMBER), `outsider@demo.local` (ADMIN of a different workspace, for isolation demos).

Stop: `Ctrl+C` the backend and frontend, then `docker compose stop db`
(`docker compose down -v` also deletes the data volume).

## Tests

```bash
cd backend
./mvnw test                                    # 27 unit tests, no database needed
ORCHESTRIX_IT_DB=true ./mvnw verify            # + 27 integration tests against orchestrix_test
# PowerShell: $env:ORCHESTRIX_IT_DB="true"; .\mvnw.cmd verify
cd ../frontend && npm run lint && npm run build
node scripts/smoke-test.mjs                    # end-to-end acceptance check against a running backend
```

The integration tests use a separate `orchestrix_test` database (created by
`scripts/init-test-db.sql` when the compose volume is first created) and truncate it between
tests. CI runs everything on every push.

## API

Base path `/api/v1`. Every call except login needs `Authorization: Bearer <token>` and
`X-Workspace-Id: <id>`. Errors are RFC 7807 Problem Details.

| Method | Path | Notes |
|---|---|---|
| POST | `/auth/login` | email + password → token |
| GET | `/me` | current user and memberships |
| GET | `/tools` | the tool allowlist with parameter docs |
| POST/GET | `/workflows` | create (DRAFT v1) / list |
| GET | `/workflows/{id}` | with all versions |
| POST | `/workflows/{id}/versions` | new immutable DRAFT version |
| POST | `/workflows/{id}/validate?version=n` | 200 with `valid` + error list |
| POST | `/workflows/{id}/publish?version=n` | 422 with errors if invalid |
| POST/GET | `/workflows/{id}/executions` | start (optional `Idempotency-Key`) / list runs |
| GET | `/executions/{id}` , `/executions/{id}/timeline` | status, tasks, approvals / audit timeline |
| POST | `/executions/{id}/cancel` | requester or OPERATOR+ |
| POST | `/executions/{id}/retry` | OPERATOR+, FAILED/TIMED_OUT only |
| POST | `/approvals/{id}/approve` , `/approvals/{id}/reject` | optional comment |
| POST/GET | `/workflow-proposals` | AI proposal from a goal / list |
| GET | `/workflow-proposals/{id}` | |
| POST | `/workflow-proposals/{id}/accept` , `/reject` | accept creates a DRAFT workflow |
| GET | `/admin/executions/failed` , `/admin/workers/health` | OPERATOR+ |

Full request/response examples: [docs/api-examples.md](docs/api-examples.md).

## Screenshots

| | |
|---|---|
| ![Workflow](docs/screenshots/workflow-detail.png) | ![Approval](docs/screenshots/execution-waiting-approval.png) |
| ![AI proposals](docs/screenshots/ai-proposals.png) | ![Operations](docs/screenshots/operations.png) |

## Limitations

This is an MVP that runs locally; it is not production-ready. Kafka, Testcontainers, a real LLM
provider, rate limiting, observability and member management are deferred. The full honest list is
in [docs/known-limitations.md](docs/known-limitations.md). Progress is tracked in
[DAILY_LOG.md](DAILY_LOG.md).
