# Known limitations

Honest list of what this MVP does not do yet. Items marked Phase 2 come from the build spec.

## Deferred (Phase 2)
- **Kafka worker path and outbox publisher.** Outbox rows are written transactionally but nothing publishes them; there is no `inbox_events` table or consumer deduplication yet. Workers poll PostgreSQL.
- **Testcontainers.** Integration tests need a running PostgreSQL and `ORCHESTRIX_IT_DB=true`.
- **Real LLM provider.** Only the deterministic fake adapter exists. No Spring AI, rate limiting, token budgets or real cost figures (cost is recorded as 0).
- **Observability.** Actuator health only; no Micrometer metrics, tracing or dashboards. Worker health shows this node's worker only.
- **Resilience4j / circuit breakers** around providers.
- **Threat-model test suite** beyond the cases already covered (cross-workspace, unknown tool, approval bypass, oversized params/output).
- **RAG / pgvector**: not started (optional in the spec).
- **Evaluation dataset** for AI proposals and prompt-version comparison.

## Simplifications in the MVP
- **Sequential worker.** Each node runs one task at a time. Several nodes can run in parallel safely (claims are atomic), but in-process parallelism is not implemented.
- **No lease heartbeat.** Leases are not renewed; tool timeouts (≤ 3 s) are far below the 30 s lease. A long-running tool would need renewal.
- **Execution-level timeout** (`TIMED_OUT` for a whole execution) is not enforced; only task leases time out.
- **Approval never answered** stays WAITING_FOR_APPROVAL until someone decides or cancels; there is no expiry.
- **Running tasks are not interrupted on cancel** (by design, ADR-007); tools have no cancellation hook.
- **DLQ** is the "failed runs" view plus operator retry; there is no separate dead-letter store.
- **Member and workspace management** (invite, change role, create workspace) has no API or UI; demo users come from the seed migration.
- **Tokens cannot be revoked** before they expire (8 h). Disabling a user or removing a membership does take effect immediately for all workspace calls.
- **JWT in sessionStorage** in the UI: simple, but readable by any script on the page if an XSS bug existed. The UI renders server data only as text.
- **Mixed clocks.** Lease expiry is set with the database clock and checked with both clocks; they must not drift much (same machine locally).
- **Tools are mocks.** `http.mock` and `notify.mock` never touch the network. Real integrations need provider idempotency keys and reconciliation for ambiguous outcomes.
- **Pagination** is fixed (latest 50/100) on list endpoints.
- **Docker Compose** was written but not run in the build environment; verify locally.
