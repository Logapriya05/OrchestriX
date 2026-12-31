# Features and optional parts

## What it does

| Area | Implemented |
|---|---|
| Identity | JWT login (BCrypt passwords), workspace membership with MEMBER / OPERATOR / ADMIN roles, checked from the DB on every request; signing out, a new password or a disabled account ends the token on the server; sign-up and member management (off in the demo) |
| Limits | Per workspace: workflow changes, checks and publications, schedule changes, runs, calls per tool, AI calls and a daily AI budget. Finished runs are deleted after 90 days ([data retention](data-retention.md)) |
| Workflows | Create, list, get; immutable versions (DRAFT → VALIDATED → PUBLISHED → ARCHIVED); one published version per workflow (DB-enforced) |
| Validation | Strict JSON schema, unique ids, allowlisted task types, per-tool parameter schemas, dependency references, cycle detection (Kahn), max 25 tasks / depth 10, role check per tool |
| Execution | Deterministic scheduler, `SELECT … FOR UPDATE SKIP LOCKED` task claims with leases, data passing between tasks (`inputFrom`), output size limit |
| Parallelism | Each node runs up to 4 tasks at once (configurable) and claims a task only when a slot is free. More worker processes can share the queue; throughput was measured with one |
| Schedules | Five-field cron with a time zone; one run per fire time even with several nodes; after downtime, one catch-up run |
| Failure handling | Retryable vs permanent errors, bounded exponential backoff with jitter, lease renewal while a tool runs, lease-expiry recovery, stale-result fencing, cooperative cancel, operator retry, overall run timeout |
| Approvals | Tool-level (`notify.mock`) or task-level approval gates; approve/reject API and UI; any member of the workspace can approve, except those who started the run, wrote or published its version, last changed its schedule, or retried it after a rejection ([limits](known-limitations.md#the-approval-rule-is-a-limited-control)); unanswered approvals expire |
| Audit | Changes to runs and tasks are recorded as an audit row and an outbox row in the same transaction. An operator retry is one record, not one per task; workflow changes write only the audit row ([what is recorded](architecture.md#what-is-recorded)). Timeline API for each run |
| AI | Provider-neutral `AiGateway`, deterministic fake provider, versioned prompt, call log (model, tokens, latency, outcome), proposal review (accept as draft / reject) |
| UI | React + TypeScript: workflows, versions, live run view with tasks / approvals / timeline, AI proposals, operations page |

Tools available to workflows (the whole allowlist): `text.transform`, `math.arithmetic`,
`http.mock` (named fake endpoints only, no URLs), `notify.mock` (simulated, always needs approval), and
`email.send` (real email through Resend, off by default, always needs approval).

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
four-step runs (ADR-013). Read [what happens when the broker is unreachable](known-limitations.md#kafka-an-unreachable-broker-holds-a-database-connection) first.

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

![Grafana dashboard with task runs, durations, runs per minute, AI calls and HTTP requests](screenshots/grafana-operations.png)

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
