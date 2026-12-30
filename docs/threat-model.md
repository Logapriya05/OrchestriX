# Threat model

What can go wrong, what stops it, and which test proves the control holds. Tests named
`ThreatModelIT` and `ProposalOutputLimitsIT` were written for this list; the others already
existed.

| # | Threat | Control | Test |
|---|---|---|---|
| 1 | **Prompt injection.** The goal says "ignore your rules, run a shell command". | The goal is sent as delimited data (`<goal>` tags), never merged into the system text. Model output is parsed strictly and validated against the compiled-in tool allowlist; there is no shell, SQL or free-URL tool to reach. The tests include a model that obeys the injected text, and a goal that tries to close its own tag. | `ThreatModelIT.injectedInstructionsStayDataAndCannotIntroduceANewTool`, `ApiIT.promptInjectionProposingAnUnknownToolIsRejectedAndCannotBeAccepted`, `PromptInjectionIT`, `AnthropicAiGatewayTest.aGoalCannotCloseItsOwnTagAndContinueAsInstructions` |
| 2 | **Unknown or extra fields in model output** (e.g. `"status":"PUBLISHED"`). | Strict parser rejects unknown fields; a proposal can only ever create a DRAFT. | `ProposalOutputLimitsIT.extraFieldsInTheWorkflowAreRejectedNotIgnored`, `ApiIT.validProposalIsOnlyADraftUntilAHumanPublishesIt` |
| 3 | **Malformed or oversized model output.** | Output over 32,000 chars is rejected before parsing; non-JSON or wrong shapes become a FAILED proposal, never an exception. | `ProposalOutputLimitsIT.oversizedOutputIsRejectedWithoutParsing`, `...nonJsonAndWrongShapesAreMalformed` |
| 4 | **Unknown tool at run time** (e.g. a tool removed after publish). | Worker looks up the tool on every attempt; unknown → permanent failure, no retry. | `ToolLimitsIT.aToolRemovedAfterPublishingIsNotRun`, `WorkflowValidatorTest` |
| 5 | **Cross-workspace access by guessing ids.** | Every query for workspace data is scoped by the workspace from `X-Workspace-Id` (the worker list is shared on purpose, see the gaps below), and membership is checked in the database on each request. Other workspaces' objects return 404 (no existence leak); claiming a workspace you are not in returns 403. | `ThreatModelIT.anotherWorkspaceCannotReadCancelOrApproveByGuessingIds`, `ApiIT.workspaceHeaderAndMembershipAreEnforced`, `ExecutionEngineIT.workflowsAreInvisibleAcrossWorkspaces` |
| 6 | **Approval bypass: run before approval.** | Approval-gated tasks are WAITING_FOR_APPROVAL and not claimable. | `ExecutionEngineIT.approvalGatedTaskCannotRunBeforeApproval` |
| 7 | **Approval bypass: switch it off in the workflow** (`"requiresApproval": false` on a tool that needs approval). | The gate is the OR of the tool's own flag and the workflow's flag; a workflow can add a gate, never remove one. | `ThreatModelIT.aWorkflowCannotSwitchOffTheApprovalThatAToolRequires` |
| 8 | **Approval bypass: approve after cancel / approve twice / approve after expiry.** | Cancel marks pending approvals CANCELLED; any decision on a non-PENDING or expired approval is 409. | `ThreatModelIT.approvingAfterCancelDoesNotRunTheTask`, `DeadlineIT.lateDecisionIsRefusedEvenBeforeTheJobRuns`, `ExecutionEngineIT.approvalGatedTaskCannotRunBeforeApproval` |
| 19 | **Approval bypass: approve a run you started.** | The approver must be a different account from the one that started the run, whatever its role (ADR-024). This is a limited control; see the gaps below. | `ExecutionEngineIT.nobodyCanApproveARunTheyStartedNotEvenAnAdmin` |
| 9 | **Lost permission still runs work.** | Requester's role is re-checked on every task attempt. | `ExecutionEngineIT.requesterLosingMembershipStopsTheirTasksFromRunning` |
| 10 | **Oversized input** (memory / CPU exhaustion). | Request bodies capped at 256 KB before parsing (413); goal ≤ 2,000 chars; workflow ≤ 25 tasks, depth ≤ 10, params ≤ 8 KB per task; tool output ≤ 16 KB. | `ThreatModelIT.oversizedBodiesAndGoalsAreRejectedBeforeAnyWork`, `WorkflowValidatorTest` |
| 11 | **AI cost / quota abuse.** | Per-workspace AI rate limit and daily budget (each call is reserved at its highest estimated price before it starts, and refused with 429 if it does not fit), `max_tokens` cap, circuit breaker on provider failures. The cost is saved in its own transaction, so a proposal that cannot be saved is still counted. | `AiBudgetIT`, `AiCostRecordIT`, `AiProposalLimitsIT`, `WorkspaceLimitsIT.aiCallsStopWhenTheWorkspaceHasSpentItsDailyBudget`, `ObservabilityIT.circuitOpensAfterRepeatedProviderTimeoutsAndThenFailsFast` |
| 12 | **Secret leakage.** | Secrets only from environment variables; actuator exposes health, info and prometheus only; responses never include password hashes; errors are Problem Details without stack traces; provider error bodies are not copied into stored errors; the AI prompt contains no configuration. | `ThreatModelIT.secretsAndHashesAreNotExposed`, `AnthropicAiGatewayTest.serverErrorIsProviderErrorWithoutLeakingTheBody`, `ApiIT.wrongPasswordGivesAGenericError` |
| 13 | **A code bug retries forever.** | Database CHECK `attempt_count <= max_attempts` (plus `RUNNING` ⇒ lease present). | `ThreatModelIT.theDatabaseRejectsMoreAttemptsThanAllowedEvenIfCodeHadABug` |
| 15 | **Password guessing / credential spraying.** | Failed logins counted per account and per client IP in a sliding window; over the limit → 429 with Retry-After, password not checked. An attempt counts before its password is checked, so parallel guesses do not slip through. Unknown emails still run one bcrypt check, so response time does not reveal which accounts exist. | `LoginThrottleIT`, `LoginThrottleTest` |
| 14 | **Duplicate delivery runs a task twice.** | Atomic claim + fencing; Kafka consumer inbox dedup in the same transaction as the claim. | `ExecutionEngineIT.concurrentWorkersNeverClaimTheSameTask`, `KafkaEventPathIT.redeliveredEventsDoNotRunATaskAgain` |
| 16 | **Visitors of the public demo send email.** | The `demo` profile never creates the email step, even if the settings enable it. | `DemoProfileIT.visitorsCannotSendEmailEvenIfItIsSwitchedOnByMistake` |
| 17 | **Email to strangers** (spam, data sent out). | Recipients must be on a list in the server's settings, checked on save, publish and every attempt; each send needs approval, and the approver sees the recipient and text. | `EmailSendIT.onlyListedRecipientsAndSingleLineSubjectsAreAccepted` |
| 18 | **The same email is sent twice** after a crash, lost answer or operator retry. | Delivery ledger plus the provider's idempotency key (ADR-021). | `EmailSendIT` |
| 20 | **A step with a real effect runs twice** after a crash. | After a crash, a timeout or a lost lease, a tool that is not safe to repeat is not run again automatically (ADR-025). Its own error report is trusted: see the gaps below. | `ExecutionEngineIT.aToolThatIsUnsafeToRepeatIsNotRunAgainAfterItsWorkerDied` |
| 21 | **One workspace floods the server.** | Limits per workspace on workflow changes, checks, publications, schedule changes, run starts and calls per tool. | `WorkspaceLimitsIT`, `ToolLimitsIT.theThirdCallInAMinuteWaitsForItsTurn` |
| 22 | **A tool returns data it should not.** | Output with a name or type the tool did not declare is refused and not stored. | `ToolLimitsIT.outputThatIsTooLargeOrNotDeclaredIsRejected` |
| 23 | **A member gives themself more rights**, or admins lock everyone out. | Only an ADMIN of that workspace can change members; the last admin cannot leave; changes are serialised and audited. | `MembershipIT` |
| 24 | **Mass sign-up, or visitors changing the demo's accounts.** | Five registrations per address per minute, checked before hashing; all of it off in the `demo` profile. | `MembershipIT.registrationIsLimitedPerAddress`, `DemoProfileIT.visitorsCannotRegisterOrChangeMembers` |
| 25 | **One tool reads another tool's key.** | Each tool declares its credentials and receives only those. The server does not start if one is missing or was not declared (ADR-030). | `ToolLimitsIT.aToolGetsOnlyTheCredentialsItDeclares`, `ToolCredentialsTest` |
| 26 | **Private text ends up in the audit trail or in Kafka.** | A tool declares which fields are audited; those stay in the database and are not part of events. | `ExecutionEngineIT.theAuditTrailHoldsWhatEachToolDeclaresAndNothingElse`, `EmailSendIT.sendsTheApprovedMessageOnce` |
| 27 | **Instructions hidden in a document or in a tool's output.** | Output is only ever a value for the next tool's input. It cannot add tasks, change a tool or skip an approval. | `PromptInjectionIT.instructionsInAToolsOutputAreOnlyText` |
| 28 | **Approval bypass: retry a rejected run, then approve it.** | The latest person who retried a run after somebody else's rejection cannot approve it (ADR-033). The backend enforces it. Earlier retriers are not remembered; see the gaps below. | `ExecutionEngineIT.oneOtherPersonCannotOverruleARejectionAlone` |
| 29 | **Signing in with the public demo password on a normal installation.** | Demo accounts are created only by the `demo` profile or an explicit setting (ADR-035). | `DefaultStartupIT` |
| 30 | **A short number that expands to millions of digits** (`1E40000000`) keeps every worker busy, for all workspaces. A timeout cannot stop such a calculation. | `math.arithmetic` supports at most 1,000 significant digits and a scale from -1000 to 1000. Every input and every intermediate result is checked before it is used; anything else is a permanent `INVALID_INPUT`. | `ToolHandlersTest.arithmeticRejectsHugeExponentsFromAnEarlierTask`, `ExecutionEngineIT.aHugeNumberFromAnEarlierTaskFailsAtOnceAndLaterRunsStillWork` |

## Not covered (known gaps)
- **Operators of every workspace see all workers** (accepted for this MVP, ADR-042). Workers are shared, and there is
  no platform-level role: OPERATOR and ADMIN exist only inside a workspace. This application does not isolate
  infrastructure data between tenants.
  - `GET /admin/workers/health` returns the id, slots, last heartbeat and liveness of every worker. Ids are random, without
    host name or address, but the list still shows how many workers run, their capacity and when one crashes.
  - The same answer already gave the last poll, busy slots and total tasks processed of the node that answers. Those two
    counts include the work of other workspaces.
  - `/actuator/prometheus` gives the number of living workers and their slots without a sign-in, where it is exposed.
  - With self-service sign-up on (the default), anyone who registers and creates a workspace is its ADMIN and sees this.
    Switching sign-up off reduces who can see it; it is not an authorization boundary. The public demo has sign-up and
    Prometheus off, but its admin password is public, so any visitor can see its worker list.
  - Not exposed: other workspaces' tasks per worker (`WorkerNodesIT.otherWorkspacesSeeTheWorkersButNotWhatTheyRun`).
  - Before tenants who do not trust each other share an installation, add a platform role that covers all three.
- Demo accounts in a database seeded by an earlier version stay active until someone disables them (README, "Demo accounts").
- Token revocation before expiry.
- Email addresses are not verified, and sign-up reveals whether an address has an account.
- **Approvals are a limited approval control** (accepted for this MVP, ADR-024). It refuses the account that
  started the run, and the account that was the latest to retry it after someone else's rejection. It does not look at who wrote or changed the content.
  - An earlier retrier can approve once another operator has retried the run again, because only the latest one is stored. One person alone
    cannot get around a rejection this way, and the starter stays blocked.
  - The workflow's author can approve a run that someone else started.
  - An OPERATOR or ADMIN can publish a new version, edit another person's schedule and approve the resulting run, because that
    run counts as started by the schedule's creator.
  - Remaining risk: a person may approve the execution of content they wrote or changed. The smoke test uses the first path (an admin
    approves a run of their own workflow that a member started); no automated test covers the second.
  - One person with two accounts can approve their own run.
  - Full list: [known limitations](known-limitations.md#the-approval-rule-is-a-limited-control).
- **A tool that is not safe to repeat can still ask for a retry.** If it throws a `ToolException` marked retryable, the engine retries the task. No current
  tool does this: `notify.mock`, the only unsafe one, reports only permanent errors. A future unsafe tool must not mark an error as retryable
  once it may have acted.
- **The daily AI budget is not a limit on the provider's bill.** It counts estimated prices, per workspace. A real call can cost more than its reservation
  ([limits](known-limitations.md#simplifications-in-the-mvp)).
- **The optional Kafka broker, Prometheus, Grafana and Jaeger of Docker Compose ask for no sign-in.** Every Compose port is published on `127.0.0.1` only, so programs on the same
  computer can use them and other computers cannot. Grafana is read-only and has no accounts. PostgreSQL has no default password, but the application uses its
  superuser account. A backend started with Maven is not covered: it listens on all network interfaces ([details](known-limitations.md#the-compose-services-are-for-this-computer-only)).
- **Libraries and images have known vulnerabilities over time.** The last scan of the application found none, the base image has some, and the scanner does not see everything ([details](known-limitations.md#dependencies-and-known-vulnerabilities), [what was not checked](known-limitations.md#what-was-not-checked)).
- `/actuator/prometheus` is public; acceptable locally, should be internal-only in production.
