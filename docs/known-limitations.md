# Known limitations

Honest list of what this MVP does not do yet. Items marked Phase 2 come from the build spec.

## Deferred (Phase 2)
- **Real-model evaluation.** The Anthropic adapter is tested against a local mock of the Messages API, not against the real API (no key in CI, no spend). Proposal quality with a real model has not been measured.
- **Tracing is not exported by default.** With a collector address set, a request and the tasks it causes form one trace (tested with Jaeger). An approval is a trace of its own, and retries run by background jobs are not linked to one.
- **RAG / pgvector**: deliberately not added (ADR-016).
- **Login throttling is per node and in memory** (5 failures per account, 20 per IP, per 15 minutes). It uses the connection's remote address; behind a reverse proxy, set `server.forward-headers-strategy` or every user shares the proxy's IP.
- **Rate-limit records have no hard maximum.** Expired ones are removed by a later call (ADR-041), but a flood from very many addresses is kept in memory for up to two windows (30 minutes for sign-in).
- **Evaluation set is small** (16 cases) and has only been run with the fake provider; real-model scores have not been measured.

## Simplifications in the MVP
- **No fairness between workspaces.** Tasks are claimed oldest first, so one busy workspace can fill all worker slots.
- **Lease renewal has no long-running tool to serve yet.** Tool timeouts (≤ 12 s) are well below the 30 s lease; renewal is tested with a test-only slow tool.
- **Kafka-triggered tasks run outside the slot limit**, one at a time on the consumer thread.
- **Schedules can overlap.** A new run starts even if the previous one is still going, for example waiting for an approval.
- **Schedules fire only while a worker node is awake.** On the free demo host, which sleeps when idle, a due schedule fires once when the app next wakes.
- **Cron follows Spring's rules.** When both day-of-month and day-of-week are set, both must match (classic cron fires when either matches). Macros such as `@daily` are not accepted.
- **Time limits are global.** Run timeout (72 h) and approval expiry (24 h) are settings for the whole installation, not per workflow, and nobody is notified before an approval expires.
- **Time limits and schedules need a worker node.** Both jobs run with the in-process worker, so with every node set to `ORCHESTRIX_WORKER_ENABLED=false` no schedule fires and nothing is timed out (late approvals are still refused).
- **Running tasks are not interrupted on cancel** (by design, ADR-007); tools have no cancellation hook.
- **DLQ** is the "failed runs" view plus operator retry; unreadable Kafka events have their own dead-letter topic.
- **Worker information is not separated by workspace.** An OPERATOR or ADMIN of any workspace sees the id, slots, last heartbeat and liveness of every worker, and the load of the node that answers. Self-service sign-up is on by default and makes whoever creates a workspace its ADMIN, so on such an installation any registered user can see this. There is no platform-level role. Accepted for this MVP; details in the [threat model](threat-model.md#not-covered-known-gaps).
- **Accounts are basic.** Email addresses are not verified, there is no invitation, password reset or account deletion, and registering or adding a member reveals whether an address has an account. Switched off in the demo.
- **Sign-up still hashes the new password inside its transaction**, so it holds a database connection meanwhile. It is limited to 5 per minute per address and node, and is off in the demo. Sign-in does not do this (ADR-038).
- **The approval rule is per account.** Someone with two accounts can approve their own run. After a rejection is overruled by a retry, a third person or the one who rejected has to approve.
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
- **Kafka is optional and off by default.** The outbox publisher marks a row published only after the broker acks it, so a crash between send and mark can publish twice; the consumer's inbox table absorbs that. Publishing stops at the first failure to keep per-execution order, except for an event Kafka can never accept, which is set aside. One node publishes at a time, so more nodes do not publish faster. One topic, no schema registry; events are JSON with a version number.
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
