# Known limitations

Honest list of what this MVP does not do yet. Items marked Phase 2 come from the build spec.

## Deferred (Phase 2)
- **Real-model evaluation.** The Anthropic adapter is tested against a local mock of the Messages API, not against the real API (no key in CI, no spend). Proposal quality with a real model has not been measured.
- **Tracing is not exported by default.** With a collector address set, a request and the tasks it causes form one trace (tested with Jaeger). An approval is a trace of its own, and retries run by background jobs are not linked to one.
- **RAG / pgvector**: deliberately not added (ADR-016).
- **Login throttling is per node and in memory** (5 failures per account, 20 per IP, per 15 minutes). It uses the connection's remote address; behind a reverse proxy, set `server.forward-headers-strategy` or every user shares the proxy's IP.
- **Rate-limit records have no hard maximum.** Expired ones are removed by a later call (ADR-041), but a flood from very many addresses is kept in memory for up to two windows (30 minutes for sign-in).
- **Evaluation set is small** (16 cases) and has only been run with the fake provider; real-model scores have not been measured.

## The approval rule is a limited control

An approval is a **limited approval control**. It refuses the person who started the run, and the person who retried it
after someone else's rejection (ADR-033). It checks nothing else (`ExecutionEngine.decideApproval`, ADR-024).

| Scenario | Current behaviour |
|---|---|
| The person who started a run approves it | Blocked, whatever their role |
| The person who retried a run after someone else's rejection approves it | Blocked, whatever their role |
| The workflow's author approves a run that someone else started | Allowed |
| An admin edits another person's schedule and approves the resulting run | Allowed. An operator can do the same |

**Remaining risk:** a person may approve the execution of content they wrote or changed, although they did not start the run.

- A scheduled run counts as started by the schedule's creator, whoever edited the schedule or published the version it runs.
- A schedule edit changes only the time, the time zone and on/off. The content comes from the published workflow version, and any
  member can publish a new version of any workflow in the workspace.
- An operator who retries a failed run may approve it, unless the retry overruled someone else's rejection (ADR-033).
- The check is per account. Someone with two accounts can approve their own run.
- The audit table records who published a version, who changed a schedule and who approved. The approval box and the run's
  timeline do not show the first two, so the approver gets no warning.

This is accepted for this MVP. Blocking authors and editors as well could leave a small team with nobody who may approve.

## Kafka: an unreachable broker holds a database connection

Known defect M-8, not fixed. It matters only with `ORCHESTRIX_KAFKA_ENABLED=true`; Kafka is off by default and in the demo.

`OutboxPublisher` sends events inside a database transaction. While it waits for Kafka, it keeps one connection, the publisher's
advisory lock and the row locks on up to 100 outbox events. The code waits at most 5 s for the answer, but `kafka.send()` can block
before that, for up to `max.block.ms`. This application does not set it, so Kafka's default of 60 s applies.

| Situation (measured on 28 December 2026) | One try took |
|---|---|
| The broker was never reached since the process started | 60 s |
| The broker stopped after the process had already sent events | 5 s |

The next try starts 200 ms later, so during an outage one connection of the node's pool (8 by default) is almost always taken. The
advisory lock limits this to one node at a time. No event is lost, and runs still finish through the PostgreSQL poller: a two-step run took 0.3 s
in the same test. A small pool or a busy node has less room for this. Until it is fixed, switch Kafka off during a long outage ([runbook](runbook.md#the-broker-cannot-be-reached)).

## Spring Boot 3.5 has no free support any more

The project uses Spring Boot 3.5.16. Spring calls it [the last open-source release of 3.5](https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/).
Open-source support for 3.5 ended on 30 June 2026 ([support dates](https://api.spring.io/projects/spring-boot/generations)), so new vulnerabilities in it are
fixed only for customers with commercial support.

The way out for Spring itself is an upgrade to 4.1, whose open-source support runs until 31 July 2027. Stopping at 4.0 would not help:
its support ends on 31 December 2026. The upgrade is a major version, has not been started and needs its own change.

Other libraries can be updated without it. A scan of the built application with Trivy on 28 December 2026 gave 47 reports. `pom.xml` now
sets newer versions of Tomcat, Jackson, the PostgreSQL driver and OpenTelemetry, which leaves 24:

| Where | Reports | Why they remain |
|---|---|---|
| Spring Boot, Spring Framework, Spring Security | 11 | No free fix for these versions |
| Kafka client and its compression libraries | 12 | Not updated. Kafka is off by default and in the demo |
| Log4j API | 1 | Not updated |

Of the 24 remaining reports, 7 are rated critical.

- One fixed report could be used without signing in: a long `tracestate` header kept the CPU busy (CVE-2026-118259 in OpenTelemetry).
- The remaining Spring reports concern features that a search did not find in this code, such as XSLT views and server-sent events. That is
  a judgement from the descriptions, not a test.
- The scan is a snapshot. Nothing repeats it automatically, and it did not cover the Docker base image.

## Simplifications in the MVP
- **Several nodes were tested on one machine only** (one API process and three workers, in the crash demo). Several machines, a load balancer and PostgreSQL failover were not tested.
- **No fairness between workspaces.** Tasks are claimed oldest first, so one busy workspace can fill all worker slots.
- **Loading a run costs one extra query per task**, because each task loads its dependencies separately: 25 queries for a run with 25 tasks, the maximum. The run page asks again every 1.5 s while the run is open.
- **Lease renewal has no long-running tool to serve yet.** Tool timeouts (≤ 12 s) are well below the 30 s lease; renewal is tested with a test-only slow tool.
- **Kafka-triggered tasks run outside the slot limit**, one at a time on the consumer thread.
- **Kafka listener concurrency:** Listener concurrency above one is unsupported with the current worker-identity scheme. Multiple listener threads can share a worker name, allowing concurrent claims to have indistinguishable worker identities and attempt numbers. Do not increase Kafka listener concurrency until worker identity and attempt ownership safely distinguish concurrent claims. The fix is deferred together with M-8.
- **Schedules can overlap.** A new run starts even if the previous one is still going, for example waiting for an approval.
- **Schedules fire only while a worker node is awake.** On the free demo host, which sleeps when idle, a due schedule fires once when the app next wakes.
- **Cron follows Spring's rules.** When both day-of-month and day-of-week are set, both must match (classic cron fires when either matches). Macros such as `@daily` are not accepted.
- **Time limits are global.** Run timeout (72 h) and approval expiry (24 h) are settings for the whole installation, not per workflow, and nobody is notified before an approval expires.
- **Time limits and schedules need a worker node.** Both jobs run with the in-process worker, so with every node set to `ORCHESTRIX_WORKER_ENABLED=false` no schedule fires and nothing is timed out (late approvals are still refused).
- **`math.arithmetic` is not exact for long decimal fractions.** A fraction written in `operands` is read from JSON as a 64-bit
  floating-point number, which keeps about 15 to 17 significant digits and drops the rest without an error: `0.12345678901234567890`
  becomes `0.12345678901234568`, and `12345678901234567890.5` becomes `12345678901234567000`. Whole numbers written without an exponent
  and results passed on with `inputFrom` arrive exactly, within the limits of 1,000 digits. `DIVIDE` always rounds to 16 digits. Do not use it for
  amounts that need more digits.
- **Running tasks are not interrupted on cancel** (by design, ADR-007); tools have no cancellation hook.
- **DLQ** is the "failed runs" view plus operator retry; unreadable Kafka events have their own dead-letter topic.
- **Worker information is not separated by workspace.** An OPERATOR or ADMIN of any workspace sees the id, slots, last heartbeat and liveness of every worker, and the load of the node that answers. Self-service sign-up is on by default and makes whoever creates a workspace its ADMIN, so on such an installation any registered user can see this. There is no platform-level role. Accepted for this MVP; details in the [threat model](threat-model.md#not-covered-known-gaps).
- **Accounts are basic.** Email addresses are not verified, there is no invitation, password reset or account deletion, and registering or adding a member reveals whether an address has an account. Switched off in the demo.
- **Sign-up still hashes the new password inside its transaction**, so it holds a database connection meanwhile. It is limited to 5 per minute per address and node, and is off in the demo. Sign-in does not do this (ADR-038).
- **Overruling a rejection needs another person.** After an operator retries a run that someone else rejected, a third person or the one who rejected has to approve.
- **A failed step that is not safe to repeat needs a person** (`OUTCOME_UNKNOWN`); the engine cannot ask the outside system.
- **Limits on changes, runs and tool calls are per node and in memory.** A task that waits for a tool limit uses up an attempt.
- **Retention deletes for good.** There is no archive or export.
- **Tool credentials are per tool, not per workspace.** All workspaces use the same key for the same tool. The keys come from environment variables; there is no secrets manager.
- **A tool's code is trusted.** A tool receives only its own credentials, but it runs inside the server process, so this stops mistakes, not a malicious tool.
- **The audit trail does not record message texts**, only the fields each tool declares.
- **Tokens cannot be revoked** before they expire (8 h). Disabling a user or removing a membership does take effect immediately for all workspace calls.
- **JWT in sessionStorage** in the UI: simple, but readable by any script on the page if an XSS bug existed. The UI renders server data only as text.
- **Mixed clocks.** Lease expiry is set with the database clock and checked with both clocks; run deadlines are set with the application clock and also checked by the database when a task is claimed; they must not drift much (same machine locally).
- **One real integration.** Only `email.send` touches the network; `http.mock` and `notify.mock` are mocks.
- **An unclear email is not resolved automatically.** If a send had no clear answer and is not retried within 23 hours, the step fails with `DELIVERY_UNKNOWN` and a person checks the provider's log. "Sent" means Resend accepted it, not that it reached the inbox; bounces are not tracked.
- **Pagination** is fixed (latest 50/100) on most list endpoints; only the workflow list has real pages. Without `page` or `size` it still returns every workflow (ADR-036), and the schedule form uses that for its dropdown.
- **The version list of a workflow has no pages.** It leaves out the definitions (ADR-044), about 150 bytes per version remain.
- **Older drafts can be larger than the limit.** The 64,000 characters are checked when a definition is stored. A larger draft stored
  before that check existed is kept and can still be validated, published and run.
- **Kafka is optional and off by default.** The outbox publisher marks a row published only after the broker acks it, so a crash between send and mark can publish twice; the consumer's inbox table absorbs that. Publishing stops at the first failure to keep per-execution order, except for an event Kafka can never accept, which is set aside. One node publishes at a time, so more nodes do not publish faster. Kafka did not make four-step runs faster in the local measurements (ADR-013). One topic, no schema registry; events are JSON with a version number.
- **Testcontainers needs Docker.** Without Docker the integration tests are skipped (reported, not failed).
- **`/actuator/prometheus` is unauthenticated** (no ids or user data in it). In production serve actuator on an internal port or network.
- **Circuit breaker only around the AI provider.** The email step has a timeout and bounded retries, but no breaker.
- **Queue gauges run a COUNT query on each scrape** (every 10 s); fine locally, would need a cheaper source at scale.
- **AI rate limit is per node and in memory.** With several nodes a workspace gets the limit on each node; a restart resets it.
- **AI cost is an estimate** from token counts and configured list prices. If a server-side fallback answers with another model, the configured (primary) prices are still used.
- **An AI call is not counted if the database is down when it returns** or the server stops during the call. The cost is saved right after the call, but not before it.
- **The daily AI budget uses the same estimate** and is checked before each call, so calls made at the same moment can go slightly over it. A call that timed out is counted at its highest possible price, because nobody knows whether it was billed.
- **The public demo is shared.** Its accounts are public, visitors see each other's data and nothing resets it automatically. The free host sleeps when idle, so the first visit is slow.
- **Docker Compose**: the `db` service was run in the build environment; the `kafka` profile was validated (`docker compose config`) and the same image ran under Testcontainers, but the compose service itself was not started there. The `app` container cannot use the `kafka` service, which advertises `localhost:9092`, so Compose does not pass the Kafka settings to it (ADR-040). The settings check (`scripts/compose-env-test.mjs`) is evidence for the tested cases, not proof of production readiness; Docker Desktop on Windows was not tested.
