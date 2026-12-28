# What happens when something fails

Each row says what the engine does by itself, and what a person has to do. Steps for the person are in
[runbook.md](runbook.md).

| What fails | What the engine does | Seen as | What a person does | Test |
|---|---|---|---|---|
| Worker dies during a task that is **safe to repeat** | Lease expires (30 s), task goes to RETRY_WAIT, another worker runs it | `TASK_LEASE_EXPIRED`, then a new attempt | Nothing | `ExecutionEngineIT.expiredLeaseIsRecoveredAndTheSlowWorkersLateResultIsDiscarded`, crash demo |
| Worker dies during a task that is **not safe to repeat** | Task and run fail. The task is not run again | `OUTCOME_UNKNOWN` | Check whether it happened, then retry or leave it | `ExecutionEngineIT.aToolThatIsUnsafeToRepeatIsNotRunAgainAfterItsWorkerDied` |
| Worker dies on the last allowed attempt | Task TIMED_OUT, run fails | Failed runs list | Retry | `ExecutionEngineIT.expiredLeaseWithNoAttemptsLeftTimesOutTheTask` |
| Slow worker reports after losing its task | Result refused: worker or attempt no longer match | `STALE_RESULT_DISCARDED` | Nothing | same as row 1, `ExecutionEngineIT.anOldAttemptCannotReportOverANewerOneWithTheSameLeaseOwner` |
| Tool takes too long | Stopped; retried only if safe to repeat | `TIMEOUT` | Nothing, or check and retry | `ToolLimitsIT.aTimeoutIsRetriedOnlyWhenTheToolIsSafeToRepeat` |
| Tool crashes with a bug | Retried only if safe to repeat; the exception text is logged, not stored | `HANDLER_ERROR` | Read the log by run id | `ToolLimitsIT.aCrashIsRetriedOnlyWhenTheToolIsSafeToRepeatAndItsMessageIsNotStored` |
| Tool reports a temporary error | Retried with growing, randomised waits, up to `maxAttempts` | `TASK_RETRY_SCHEDULED` | Nothing | `ExecutionEngineIT.retriesNeverExceedMaxAttemptsAndFailureCancelsDependents` |
| Tool reports a permanent error, or its output is too large, undeclared or of the wrong type | Fails at once | `OUTPUT_TOO_LARGE`, `INVALID_OUTPUT`, ... | Fix the workflow | `ToolLimitsIT.outputThatIsTooLargeOrNotDeclaredIsRejected` |
| Workspace uses a tool too often | Task waits until it is allowed again. Each wait uses up one attempt | `RATE_LIMITED` | Nothing, or retry later | `ToolLimitsIT.theThirdCallInAMinuteWaitsForItsTurn` |
| Nobody answers an approval | Approval expires after 24 h, run fails | `APPROVAL_EXPIRED` | Retry, which asks again | `DeadlineIT` |
| Run never ends | TIMED_OUT after 72 h | Failed runs list | Retry | `DeadlineIT` |
| Requester loses access during a run | Their next task fails | `NOT_AUTHORIZED` | Someone else starts the run | `ExecutionEngineIT.requesterLosingMembershipStopsTheirTasksFromRunning` |
| PostgreSQL is down | Nothing is claimed. A task that finishes meanwhile waits up to 30 s to save its result; after that its lease expires and it is recovered like any task whose worker died. Requests answer 503 after up to 30 s, and readiness reports DOWN | `/actuator/health/readiness` | Bring it back; work continues by itself | Tried by hand on 23 December 2026: PostgreSQL killed for 20 s and for 45 s with 8 runs in progress, and all of them completed. `GlobalExceptionHandlerTest` covers the 503 |
| Kafka is down | Events wait in the outbox; the poller still finds every task. The publisher holds one database connection for 5 to 60 s per try ([known defect](known-limitations.md#kafka-an-unreachable-broker-holds-a-database-connection)) | Outbox backlog grows | Bring it back; events are sent in order. In a long outage, [switch Kafka off](runbook.md#the-broker-cannot-be-reached) | `OutboxPublisherIT` checks the order with a simulated broker. The connection was measured by hand on 28 December 2026 |
| Consumer is down or slow | Events wait in Kafka; the poller still finds every task | `orchestrix_events_consumer_lag` grows | Restart it; it catches up | `KafkaEventPathIT.consumerLagGrowsWhileTheConsumerIsDownAndDropsToZeroWhenItCatchesUp` |
| Kafka can never accept an event | That event is set aside, the rest continue | `orchestrix_outbox_set_aside_total` | [Runbook](runbook.md#an-outbox-event-was-set-aside) | `OutboxPublisherIT.anEventKafkaCanNeverAcceptIsSetAsideAndDoesNotBlockTheRest` |
| Consumer cannot read an event | Moved to `orchestrix.events.dlt`, partition continues | `orchestrix_events_dead_lettered_total` | [Runbook](runbook.md#events-in-the-dead-letter-topic) | `KafkaEventPathIT.anEventTheConsumerCannotReadGoesToTheDeadLetterTopicAndTheNextOneStillRuns` |
| Kafka delivers an event twice | Second one ignored (inbox table) | Nothing | Nothing | `KafkaEventPathIT.redeliveredEventsDoNotRunATaskAgain` |
| Process dies between saving and publishing | Both are one transaction, so the event is still in the outbox | Nothing | Nothing | `OutboxPublisherIT` |
| Email provider's answer is lost | Sent again with the same key, which the provider ignores as a repeat | `DELIVERY_UNKNOWN` after 23 h without an answer | Check the provider's log | `EmailSendIT` |
| AI provider is slow or down | The call is stopped and the proposal fails; after repeated failures calls stop for 30 s | `TIMEOUT`, `CIRCUIT_OPEN` | Write the workflow by hand | `ObservabilityIT`, `AiTimeoutIT` |
