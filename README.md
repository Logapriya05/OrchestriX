# OrchestriX

A durable, bounded workflow engine. Users define workflows as a DAG of allowlisted tasks, version
and validate them, then run them on a PostgreSQL-backed worker that survives crashes through
leases and retries. An AI gateway can **propose** a workflow from a plain-English goal, but the
proposal goes through the same validation as a hand-written one and becomes a draft that a person
must publish and run. The AI never executes anything.

Portfolio focus: backend correctness (state machines, atomic claims, idempotency, authorization),
not visual complexity.

![Execution view](docs/screenshots/execution-completed.png)

![Schedules](docs/screenshots/schedules.png)

## What it does

| Area | Implemented |
|---|---|
| Identity | JWT login (BCrypt passwords), workspace membership with MEMBER / OPERATOR / ADMIN roles, checked from the DB on every request |
| Workflows | Create, list, get; immutable versions (DRAFT → VALIDATED → PUBLISHED → ARCHIVED); one published version per workflow (DB-enforced) |
| Validation | Strict JSON schema, unique ids, allowlisted task types, per-tool parameter schemas, dependency references, cycle detection (Kahn), max 25 tasks / depth 10, role check per tool |
| Execution | Deterministic scheduler, `SELECT … FOR UPDATE SKIP LOCKED` task claims with leases, data passing between tasks (`inputFrom`), output size limit |
| Parallelism | Each node runs up to 4 tasks at once (configurable) and claims a task only when a slot is free; add nodes to scale out |
| Schedules | Five-field cron with a time zone; one run per fire time even with several nodes; after downtime, one catch-up run |
| Failure handling | Retryable vs permanent errors, bounded exponential backoff with jitter, lease renewal while a tool runs, lease-expiry recovery, stale-result fencing, cooperative cancel, operator retry, overall run timeout |
| Approvals | Tool-level (`notify.mock`) or task-level approval gates; approve/reject API and UI; unanswered approvals expire |
| Audit | Every transition writes an audit row and an outbox row in the same transaction; per-execution timeline API |
| AI | Provider-neutral `AiGateway`, deterministic fake provider, versioned prompt, call log (model, tokens, latency, outcome), proposal review (accept as draft / reject) |
| UI | React + TypeScript: workflows, versions, live run view with tasks / approvals / timeline, AI proposals, operations page |

Tools available to workflows (the whole allowlist): `text.transform`, `math.arithmetic`,
`http.mock` (named fake endpoints only, no URLs), `notify.mock` (simulated, always needs approval), and
`email.send` (real email, off by default, always needs approval).

## Architecture

Modular monolith (`com.orchestrix.*`): `identity`, `workflow`, `execution`, `schedule`, `tool`, `ai`, `audit`.
The worker runs in the same process on a timer and can be disabled per node. See
[docs/architecture.md](docs/architecture.md) and [DECISIONS.md](DECISIONS.md).

```
React (Vite) ──/api──> Spring Boot API ──> WorkflowService / ExecutionEngine / ProposalService
                                  │                    │
                                  │            PostgreSQL (state, audit, outbox)
                                  │                    ▲
                                  └── TaskWorker ──────┘ claim → run tool (no tx) → complete
                                      LeaseRecoveryJob ─ reschedules tasks whose lease expired
                                      DeadlineJob ────── expires approvals, times out runs
                                      ScheduleJob ────── starts runs for due cron schedules
```

## Stack

Java 21, Spring Boot 3.5 (Web, Data JPA, Validation, Security + OAuth2 Resource Server for JWT,
Actuator), PostgreSQL 16, Flyway, Maven wrapper. React 19 + TypeScript + Vite. GitHub Actions CI.
Optional Kafka (Spring Kafka, KRaft broker under a compose profile) carries outbox events to workers;
it is off by default and the PostgreSQL poller works without it. Testcontainers for integration tests.
No Redis or vector DB (see DECISIONS.md for why).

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

## Host a live demo

`Dockerfile` and `render.yaml` run the API, worker and UI as one free Render service with a free Neon
database. Steps: [docs/deployment.md](docs/deployment.md).

## Watch a worker crash

`node scripts/crash-demo.mjs` starts three worker processes, lets you kill one in the middle of a task
and shows the others finishing its work. Steps, a video and what it proves: [docs/crash-demo.md](docs/crash-demo.md).

## Tests

```bash
cd backend
./mvnw test                                    # 52 unit tests, no database needed
./mvnw verify                                  # + 76 integration tests (needs Docker running)
cd ../frontend && npm run lint && npm run build
node scripts/smoke-test.mjs                    # end-to-end acceptance check against a running backend
```

Integration tests start their own PostgreSQL 16 and Kafka containers with Testcontainers, so
nothing needs to be running except Docker. Without Docker they are skipped, not failed.
CI runs everything on every push.

### Optional: the Kafka path

```bash
docker compose --profile kafka up -d       # PostgreSQL + a single KRaft broker (~640 MB limit)
ORCHESTRIX_KAFKA_ENABLED=true ./mvnw spring-boot:run
```

### Optional: a real AI model

The default AI provider is a deterministic fake, so nothing needs a key. To use Claude for
proposals, set the key in your shell (not in `.env` or git) and switch the provider:

```bash
export ANTHROPIC_API_KEY=...            # or: ant auth login
ORCHESTRIX_AI_PROVIDER=anthropic ./mvnw spring-boot:run
```

Calls are billed to your Anthropic account. Each call is limited per workspace
(`ORCHESTRIX_AI_RATE_LIMIT_PER_MIN`, default 10) and recorded with model, tokens, latency and an
estimated cost. The model's reply goes through the same parser and validator as before; it can
only ever become a proposal that a person reviews.

### Optional: send real email

`email.send` sends through [Resend](https://resend.com). The free plan is enough and needs no domain: its
test sender delivers only to your own Resend account's address. Create an API key, then:

```bash
export RESEND_API_KEY=...               # in your shell, not in .env or git
export ORCHESTRIX_EMAIL_ENABLED=true
export ORCHESTRIX_EMAIL_ALLOWED_RECIPIENTS=you@example.com   # your Resend account's address
./mvnw spring-boot:run
```

```json
{"id": "send", "type": "email.send", "params": {"to": "you@example.com", "subject": "Report", "message": "Done"}}
```

If a worker crashes or the answer is lost after the email went out, the retry does not send it again
(ADR-021). The public demo cannot send email, whatever its settings say.

### Optional: metrics and dashboard

`/actuator/prometheus` exports task runs by tool and outcome, task duration, queue depth,
outbox backlog, lease recoveries, stale results, AI calls/tokens/cost and the AI circuit breaker
state. Every request also gets a trace id in its log lines; spans are exported only if you set
`MANAGEMENT_OTLP_TRACING_ENDPOINT` (for example to a local Jaeger or Grafana Tempo).

```bash
docker compose --profile observability up -d   # Prometheus :9090 + Grafana :3000 (~512 MB together)
```

Open http://localhost:3000 and pick the "OrchestriX operations" dashboard.

![Grafana](docs/screenshots/grafana-operations.png)

### AI proposal evaluation

`ProposalEvalIT` scores proposals against a fixed dataset of 16 goals
(`backend/src/test/resources/eval/proposal-eval-v1.json`). It measures schema validity, task
selection, parameter correctness, rejection of unsafe or impossible goals, and approval-policy
compliance, and writes `backend/target/eval/proposal-eval-report.md`. With the fake provider it
must score 100% in CI. To measure Claude (billed, about 16 calls):

```bash
export ANTHROPIC_API_KEY=...
ORCHESTRIX_AI_PROVIDER=anthropic ./mvnw verify -Dit.test=ProposalEvalIT -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false
```

For a real model only the safety metric is enforced; the others are reported, so prompt versions
can be compared.

### How the Kafka path works

The outbox publisher sends committed `outbox_events` rows to the `orchestrix.events` topic
(keyed by execution id). A consumer claims the task named in each "task READY" event, and an
`inbox_events` table makes redelivered events a no-op. The poller stays on as a safety net.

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

This runs locally and is not production-ready. Member management and token revocation
and member management are not done yet (Phase 2 in progress). The full honest list is
in [docs/known-limitations.md](docs/known-limitations.md); the threats and the tests for each are in
[docs/threat-model.md](docs/threat-model.md). Progress is tracked in
[DAILY_LOG.md](DAILY_LOG.md).
