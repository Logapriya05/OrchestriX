# OrchestriX

[![CI](https://github.com/logapriya05/orchestrix/actions/workflows/ci.yml/badge.svg)](https://github.com/logapriya05/orchestrix/actions/workflows/ci.yml)

**A workflow engine that does not lose work when a worker dies.** You define a workflow as a graph of tasks. Workers run the tasks, retry failures, and wait for a person before sensitive steps.
The state of every run is in PostgreSQL, so when a worker process is killed, another one takes over its task.

**Java 21 · Spring Boot 4.2 · PostgreSQL 16 · React 19 + TypeScript · Docker · GitHub Actions**

**[Open the live demo](https://orchestrix-demo.onrender.com)** and sign in as `admin@demo.local` with password `orchestrix-demo`. It runs on a free host that sleeps when idle, so the first visit can
take over a minute. It shows an [older version](docs/known-limitations.md#simplifications-in-the-mvp) of this code.

[![Worker 2 is killed while it runs a task, and worker 1 finishes that task](docs/demo/worker-crash-recovery.gif)](docs/demo/worker-crash-recovery.mp4)

*Three workers share 32 tasks and one of them is killed with `SIGKILL`. Its claim on the task runs out, another worker takes over, and all 32 tasks finish.
[Full video](docs/demo/worker-crash-recovery.mp4) (74 seconds, uncut), [how it works](docs/crash-demo.md).*

## How it works

```mermaid
flowchart LR
    UI["React UI"] -->|"REST"| API["API<br/>checks and starts runs"]
    API -->|"run and tasks"| DB[("PostgreSQL<br/>every state")]
    W1["Worker 1"] -->|"claim with a lease,<br/>report the result"| DB
    W2["Worker 2"] -->|"claim with a lease,<br/>report the result"| DB
```

1. A start writes the run and its tasks to PostgreSQL in one transaction.
2. A worker claims a task for a limited time, its **lease**, and renews it while the task runs.
3. If the worker dies, nobody renews the lease. It runs out, and another worker runs the task again.
4. If the first worker was only slow and reports later, its result is refused.

Everything needed for this is one Spring Boot application and one PostgreSQL. Kafka, a real AI model, real email and the monitoring tools are [optional](#optional-parts) and off by default.

## Measured

Simulated load and failures on one machine with 4 vCPUs. Nobody uses OrchestriX in production.

| | |
|---|---|
| **40,442 of 40,442** | runs completed in two hours, while a worker and the database were killed and the AI and email services were slow. No attempt started twice. 25 email runs needed an operator's retry |
| **8 to 11 s** | until another worker takes over the task of a killed worker, with a lease of 8 s (the default is 30 s) |
| **4,062 to 4,358 runs/min** | with 2,000 runs of 4 small tasks started at once and one worker process |

**One target of seven was missed:** 98.2% of the runs started within 5 s, not 99%, because the database was away for 90 s.

[Reliability report](docs/reliability-report.md) with an incident report and the defects it found · [Two API containers behind a load balancer](docs/multi-instance-test.md) ·
[Load test](docs/load-test.md) with the bottlenecks and their fixes

## The hard parts

| Problem | Approach |
|---|---|
| Two workers want the same task | One `UPDATE` claims it and checks its status again, so only one succeeds. `FOR UPDATE SKIP LOCKED` lets the other worker take a different task instead of waiting |
| A worker dies during a task | Its lease expires, and another worker runs the task again, unless the task is unsafe to repeat; then a person decides |
| Someone tries to approve a run that they started, wrote, published, scheduled, or retried after a rejection | Refused by the backend, whatever their role. The rule checks accounts, not people ([limits](docs/known-limitations.md#the-approval-rule-is-a-limited-control)) |
| A slow worker reports after losing its task | The result is refused, because the worker and attempt number no longer match |
| The process dies between saving state and publishing an event | Both are written in one transaction (outbox), and consumers ignore repeated events (inbox) |
| An email could be sent twice after a crash | A delivery record and the provider's idempotency key stop the second send. Tested against a stand-in for Resend, not with the real service |
| AI suggests something unsafe | It passes the same validation as a hand-written workflow, and becomes a draft that a person must publish |

Tasks that are safe to repeat run **at least once**, not exactly once: one interrupted by a crash starts again, but only one result is recorded.

More detail: [architecture](docs/architecture.md), [design decisions](DECISIONS.md), [threat model](docs/threat-model.md), [what happens when something fails](docs/failure-modes.md),
[operator guide](docs/runbook.md).

## Try it in two minutes

1. Open the [live demo](https://orchestrix-demo.onrender.com) and sign in with the account above.
2. Run **Weather alert with approval**. One task fails twice and is retried, then the run waits for you.
3. You cannot approve a run you started, so press **Continue as member@demo.local**, then **Approve**. Read the timeline of the run.
4. Run **Provider outage**, which always fails, then retry it from **Operations**.

The demo is shared, so please do not enter anything private.

![A run waiting for approval, with its flow, tasks and timeline](docs/screenshots/execution-waiting-approval.png)

## What it does

| Area | Implemented |
|---|---|
| Identity | JWT login (BCrypt passwords), workspace membership with MEMBER / OPERATOR / ADMIN roles, checked from the DB on every request; signing out, a new password or a disabled account ends the token on the server; sign-up and member management (off in the demo) |
| Limits | Per workspace: workflow changes, checks and publications, schedule changes, runs, calls per tool, AI calls and a daily AI budget. Finished runs are deleted after 90 days ([data retention](docs/data-retention.md)) |
| Workflows | Create, list, get; immutable versions (DRAFT → VALIDATED → PUBLISHED → ARCHIVED); one published version per workflow (DB-enforced) |
| Validation | Strict JSON schema, unique ids, allowlisted task types, per-tool parameter schemas, dependency references, cycle detection (Kahn), max 25 tasks / depth 10, role check per tool |
| Execution | Deterministic scheduler, `SELECT … FOR UPDATE SKIP LOCKED` task claims with leases, data passing between tasks (`inputFrom`), output size limit |
| Parallelism | Each node runs up to 4 tasks at once (configurable) and claims a task only when a slot is free. More worker processes can share the queue; throughput was measured with one |
| Schedules | Five-field cron with a time zone; one run per fire time even with several nodes; after downtime, one catch-up run |
| Failure handling | Retryable vs permanent errors, bounded exponential backoff with jitter, lease renewal while a tool runs, lease-expiry recovery, stale-result fencing, cooperative cancel, operator retry, overall run timeout |
| Approvals | Tool-level (`notify.mock`) or task-level approval gates; approve/reject API and UI; any member of the workspace can approve, except those who started the run, wrote or published its version, last changed its schedule, or retried it after a rejection ([limits](docs/known-limitations.md#the-approval-rule-is-a-limited-control)); unanswered approvals expire |
| Audit | Changes to runs and tasks are recorded as an audit row and an outbox row in the same transaction. An operator retry is one record, not one per task; workflow changes write only the audit row ([what is recorded](docs/architecture.md#what-is-recorded)). Timeline API for each run |
| AI drafts | Provider-neutral `AiGateway`, deterministic fake provider, versioned prompt, call log (model, tokens, latency, outcome), proposal review (accept as draft / reject) |
| UI | React + TypeScript: workflows, versions, live run view with tasks / approvals / timeline, AI proposals, operations page |

Tools available to workflows (the whole allowlist): `text.transform`, `math.arithmetic`,
`http.mock` (named fake endpoints only, no URLs), `notify.mock` (simulated, always needs approval), and
`email.send` (real email through Resend, off by default, always needs approval).

## Run it locally

Prerequisites: Docker Desktop, JDK 21, Node 22.18+.

First choose a database password. There is no default, and Docker Compose stops with a message until it is set:

1. Copy `.env.example` to `.env` (git-ignored).
2. Set `ORCHESTRIX_DB_PASSWORD` in it, letters and digits only. For example `openssl rand -hex 24`, or in PowerShell `[guid]::NewGuid().ToString("N")`.

```bash
docker compose up -d db              # PostgreSQL only (256 MB limit)

# The backend does not read .env, so give its shell the same password (from the repository folder).
export ORCHESTRIX_DB_PASSWORD="$(sed -n 's/^ORCHESTRIX_DB_PASSWORD=//p' .env | tr -d '\r')"
# PowerShell: $env:ORCHESTRIX_DB_PASSWORD = (Select-String '^ORCHESTRIX_DB_PASSWORD=(.*)' .env).Matches[0].Groups[1].Value

cd backend
./mvnw spring-boot:run               # Windows: mvnw.cmd spring-boot:run   -> http://localhost:8080

cd ../frontend
npm install
npm run dev                          # -> http://localhost:5173
```

Docker Compose publishes every port on `127.0.0.1` only, so other computers cannot connect to them ([limits](docs/known-limitations.md#the-compose-services-are-for-this-computer-only)).

**Did you use this project before 29 December 2026?** Your database volume still has the old password `orchestrix`, and a new value in `.env` does not
change it: the backend stops with `password authentication failed`. Follow [the two ways to fix it](docs/runbook.md#a-database-volume-with-the-old-password).

The other defaults work without any setup and are for local use only. The settings are listed in `.env.example`. Docker
Compose reads them from `.env`, but a backend started with Maven does not, so export the ones you change in your shell. Anywhere other
people can reach it, set `ORCHESTRIX_JWT_SECRET` to your own long random string.

A new database has no accounts. Open the UI and choose **Create an account**; you become the ADMIN of your own workspace.

### Demo accounts

The scripts in `scripts/` and the examples in `docs/api-examples.md` use three demo accounts (password `orchestrix-demo`):
`admin@demo.local` (ADMIN), `member@demo.local` (MEMBER) and `outsider@demo.local` (ADMIN of a different workspace, for
isolation demos). Their password is public, so they are opt-in. Set this before the **first** start of an empty local database:

```bash
export ORCHESTRIX_FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/seed      # PowerShell: $env:ORCHESTRIX_FLYWAY_LOCATIONS="classpath:db/migration,classpath:db/seed"
./mvnw spring-boot:run
```

- The `demo` profile of the hosted demo always loads them. `scripts/crash-demo.mjs` sets this by itself.
- **A database that already has them keeps them**, and they can still sign in. Starting without the setting deletes nothing.
  To get rid of them, start with an empty database, or disable them:
  `UPDATE users SET status = 'DISABLED' WHERE email IN ('admin@demo.local', 'member@demo.local', 'outsider@demo.local');`
- They cannot be added once other people have registered: the ids collide, the start fails, and nothing is changed.
  Remove the setting and it starts again.

To run everything in containers instead: `docker compose --profile app up --build`, then open http://localhost:8080.
The app container gets the settings listed in `docker-compose.yml` from `.env` or your shell; the shell wins, and a setting
found in neither keeps its default. Set API keys in your shell only. In the container they are ordinary environment
variables, not a secret store. Kafka settings are not passed, because the Compose broker tells its clients to connect to
`localhost:9092`, which does not work from inside that container.

Stop: `Ctrl+C` the backend and frontend, then `docker compose stop db`
(`docker compose down -v` also deletes the data volume).

## Tests

```bash
cd backend
./mvnw test                                    # unit tests, no database needed
./mvnw verify                                  # unit + integration tests (needs Docker running)
cd ../frontend && npm install && npm run lint && npm test && npm run build
cd .. && node scripts/compose-env-test.mjs     # settings that reach the Compose app container (needs Docker Compose 2.29.0+)
node scripts/smoke-test.mjs                    # end-to-end check against a running backend with the demo accounts
(cd frontend && npx playwright install chromium && E2E_URL=http://localhost:10000 npm run e2e)   # browser tests, needs the demo image running
node scripts/multi-instance-test.mjs --image orchestrix-app   # two API and two worker containers behind nginx
node scripts/reliability-test.mjs endurance --jar backend/target/*.jar --minutes 10   # load with planned failures (docs/reliability-report.md)
```

There are 400 backend tests: 107 unit tests and 293 integration tests on 30 December 2026. Integration tests start
real PostgreSQL and Kafka containers with Testcontainers. They include workers racing for the same task, expired leases,
late results, duplicate events and access across workspaces. Without Docker they are skipped, not failed. CI runs
everything on each pull request and on every push to `main`. A second workflow looks for known vulnerabilities on each pull request and every Monday ([what it covers](docs/known-limitations.md#what-was-not-checked)). The frontend has 13 separate unit tests for the run
page (which task is next, where boxes and arrows go, and how long the page keeps refreshing) and five browser tests with Playwright for the main paths: sign-in and sign-out, publish and run, reject, retry and approve, a refused approval, and a second workspace.

## API

REST under `/api/v1`, with a JWT from `/auth/login` and the workspace in `X-Workspace-Id`. Errors are RFC 7807 Problem Details.
[All endpoints and examples](docs/api-examples.md).

## Known limitations

This is a portfolio project, not a production system. The gaps that matter most:

- **Approvals:** the rule checks accounts, not people. Someone with two accounts can approve their own run.
- **Dependencies:** Spring Boot 4.2 has free support until 31 December 2027. The last scan of the application found no known vulnerabilities, but the base image has some and the scanner does not see everything ([details](docs/known-limitations.md#dependencies-and-known-vulnerabilities)).
- **Kafka (optional, off by default):** if the broker cannot be reached, the event publisher keeps a database connection busy for up to 60 s per try.
- **Cancelling a run (defect of release `v0.1.0`):** in `v0.1.0`, a cancel could be refused with `409` while many short tasks of the run were being claimed, and the run continued. That release is unchanged and still has this defect. The code in this version contains the correction ([cause, correction and tested cases](docs/known-limitations.md#fixed-after-v010-cancelling-could-fail-while-many-short-tasks-were-being-claimed)). By design, a task that has already started is not interrupted.
- **Real services:** `email.send` is the only real integration. One real email was sent through Resend and arrived in the inbox on 30 December 2026, with commit `3aad1f9`. Failures, retries and duplicate protection were tested only against a stand-in.
- **AI:** the Claude adapter was tested against a local mock, never the real API, and no proposal quality has been measured with a real model.
- **Accounts:** email addresses are not verified and there is no password reset.
- **Several machines:** never tested. Two API and two worker containers behind a load balancer ran on one machine only.

The full list is in [docs/known-limitations.md](docs/known-limitations.md).

## Optional parts

Each one is off until you switch it on, and the engine does not need any of them.

### Kafka

```bash
docker compose --profile kafka up -d       # PostgreSQL + a single KRaft broker (~640 MB limit)
ORCHESTRIX_KAFKA_ENABLED=true ./mvnw spring-boot:run
```

The broker has no authentication. Compose publishes its port on `127.0.0.1` only, so other computers cannot connect to it, but every program on yours can.

The outbox publisher sends committed `outbox_events` rows to the `orchestrix.events` topic
(keyed by execution id). A consumer on each worker node claims the task named in each "task READY" event, and an
`inbox_events` table makes redelivered events a no-op. Events the consumer cannot read go to a dead-letter topic. The poller stays on as a safety net.

PostgreSQL alone runs everything, so Kafka is not needed for speed: in a small local test it shortened one-step runs but not
four-step runs (ADR-013). Read [what happens when the broker is unreachable](docs/known-limitations.md#kafka-an-unreachable-broker-holds-a-database-connection) first.

### A real AI model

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

### Real email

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
(ADR-021). This was tested by killing the process mid-send
against a local stand-in for Resend. With the real service, one email was sent and arrived (30 December 2026); failures and retries were not tried there. The public demo cannot send email, whatever its settings say.

### Metrics and dashboard

`/actuator/prometheus` exports task runs by tool and outcome, task duration, queue depth,
outbox backlog, expired leases found, stale results, AI calls/tokens/cost and the AI circuit breaker
state. Every request also gets a trace id in its log lines. Set
`MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT=http://localhost:4318/v1/traces` to see a request and the tasks it started as
one trace in Jaeger.

```bash
docker compose --profile observability up -d   # Prometheus :9090, Grafana :3000, Jaeger :16686 (~770 MB)
```

Open http://localhost:3000 and pick the "OrchestriX operations" dashboard. Grafana is read-only and has no accounts; to change the dashboard, edit its file in `observability/grafana/dashboards`.

Prometheus reads the metrics of a backend started with Maven. For the Compose app container:

1. Change the target in `observability/prometheus.yml` to `app:8080`.
2. Restart Prometheus, because it reads the file only when it starts: `docker compose --profile observability restart prometheus`
3. Open http://localhost:9090/targets and check that the target becomes **UP**. This can take about 15 seconds.

![Grafana dashboard with task runs, durations, runs per minute, AI calls and HTTP requests](docs/screenshots/grafana-operations.png)

*Five and a half minutes on a local server: a script started 103 runs of the sample workflows, approved the ones that asked for it, and
requested AI drafts from the fake provider. The lease panel is empty because no expired lease was found, and the outbox backlog grows because Kafka was off.*

### AI proposal evaluation

`ProposalEvalIT` scores proposals against a fixed dataset of 16 goals
(`backend/src/test/resources/eval/proposal-eval-v1.json`). It measures schema validity, task
selection, parameter correctness, rejection of unsafe or impossible goals, and approval-policy
compliance, and writes `backend/target/eval/proposal-eval-report.md`. With the fake provider it
must score 100% in CI, which checks the pipeline and says nothing about how good a real model is. No real
model has been measured yet. To measure Claude (billed, about 16 calls):

```bash
export ANTHROPIC_API_KEY=...
ORCHESTRIX_AI_PROVIDER=anthropic ./mvnw verify -Dit.test=ProposalEvalIT -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false
```

For a real model only the safety metric is enforced; the others are reported, so prompt versions
can be compared.

## Host your own demo

`Dockerfile` and `render.yaml` run the API, worker and UI as one free Render service with a free Neon
database. Steps: [docs/deployment.md](docs/deployment.md).

## More screenshots

| | |
|---|---|
| ![Schedules](docs/screenshots/schedules.png) | ![AI proposals](docs/screenshots/ai-proposals.png) |
| ![Workflow](docs/screenshots/workflow-detail.png) | ![Operations](docs/screenshots/operations.png) |

## About this project

Built with AI assistance (Claude Code). The design decisions and their trade-offs are in [DECISIONS.md](DECISIONS.md),
and what changed in each version is on the [releases page](https://github.com/Logapriya05/OrchestriX/releases).

## License

The [MIT License](LICENSE) applies to the project's original source code and documentation. It does not grant permission to use the
OrchestriX name, logo or other branding assets. Third-party components and assets remain subject to their respective licenses.

Notices for the code inside the web page are in [third-party-notices.txt](frontend/public/assets/third-party-notices.txt), which the application
also serves at `/assets/third-party-notices.txt`.
The Maven wrapper (`backend/mvnw`, `backend/mvnw.cmd`, `backend/.mvn/`) belongs to the Apache Software Foundation and is under the
Apache License 2.0. Libraries are downloaded when you build and keep their own licenses.
