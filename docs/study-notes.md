# Study notes: the last round of fixes

One section per fix: the problem, the change, where to read it, and what an interviewer may ask. Read the
code before the answer. If you can explain a section without looking, you own it.

## 1. You cannot approve a run you started

**Problem.** Any member could approve, including the person who started the run, so one person could start and
approve the same run.

**Change.** In `ExecutionEngine.decideApproval`: if the decision is "approve" and the approver's id equals
the run's `requestedBy`, answer 403. This happens on the server, after the run's row is locked. The disabled
button in `ExecutionPage.tsx` is only a hint for the user.

**Test.** `ExecutionEngineIT.nobodyCanApproveARunTheyStartedNotEvenAnAdmin`.

- *Why does this also apply to admins?* A role says what you may do in general. This rule is about two
  different people for one run: one starts it, another approves it. The idea is called **separation of duties**. This is a
  limited form of it, not the complete one.
- *Why may you reject your own run?* Rejecting only stops work, so it needs no second person.
- *Why is hiding the button not enough?* Anyone can call the API directly.
- *How would you get around it?* Write the workflow and let someone else start it. Or, as an operator or admin, change the workflow, edit
  another person's schedule and approve the run it starts. Or use a second account. All three are accepted, known limits.
- *Why not block authors and editors too?* In a small team nobody might be left to approve. So never say that self-approval is
  impossible: a person can still approve content they wrote or changed.

## 2. A step that is unsafe to repeat is not run twice

**Problem.** A worker claims a task and dies. Did the message go out before it died? Nobody can know from
the database alone. Recovery always ran the task again, so a message could be sent twice.

**Change.** Each tool declares `idempotent`. In `ExecutionEngine.recoverExpiredLease`:

| Tool | After a crash |
|---|---|
| Safe to repeat | Run it again |
| Not safe to repeat | Fail with `OUTCOME_UNKNOWN`; a person checks and decides |

`TaskWorker.execute` uses the same rule for timeouts, unexpected exceptions and interruptions.

**Test.** `ExecutionEngineIT.aToolThatIsUnsafeToRepeatIsNotRunAgainAfterItsWorkerDied`.

- *What does idempotent mean?* Doing it twice has the same effect as doing it once. Setting a value to 5 is; adding 5 is not.
- *Is this exactly once?* No. If a process can die between the effect and the record of it, no engine can
  promise that alone. You choose: repeat (at least once) or stop (at most once). This engine chooses per tool.
- *Then how can `email.send` be retried?* It stores a key before sending and repeats with the same key, and
  the provider ignores the repeat. The outside system has to help.
- *Why fail and not ask the outside system?* Most systems have no way to ask "did you get this?".

## 3. Login keys

**Problem.** The default signing key was in the public code, so anyone could forge a login.

**Change.** `SecurityConfig`: if only a published key is configured, make a random one at startup and warn.

- *What does the key do?* It signs the token. The server trusts any token with a valid signature, so whoever has the key can be anyone.
- *What is the cost?* A restart signs everyone out, and several nodes need the same configured key.

## 4. Limits

**Problem.** Only sign-in and AI calls were limited.

**Change.** `SlidingWindow` keeps the times of the calls in the last minute per workspace. API calls over the limit get
429 and `Retry-After`. A task over its tool's limit goes back to RETRY_WAIT until there is room. AI also
has a daily budget, summed from the stored calls.

- *Sliding or fixed window?* A fixed window allows a double burst around the minute change. A sliding one does not, but it stores each timestamp.
- *What breaks with three nodes?* Each counts alone, so the real limit is three times as high. A shared counter (Redis) would fix it.
- *Why can the AI budget be exceeded slightly?* It is checked before the call, and calls made at the same moment do not see each other's cost.

## 5. Bad events do not block good ones

**Problem.** The publisher stops at the first failure to keep order. If Kafka can never accept an event,
for example because it is too large, everything behind it waits forever. This is called a **poison message**.

**Change.** `OutboxPublisher.canNeverBeSent` picks out errors about the message itself, and only those events
are set aside. On the consumer side, unreadable events go to a **dead-letter topic** (`KafkaConfig`).

- *Why not set aside after five failures?* A 10-minute Kafka outage would then set every event aside.
- *Can a dead-lettered event lose work?* No. PostgreSQL holds the queue and the poller finds the task anyway.
- *Why a version number in each event?* Producer and consumer are deployed at different times, so a consumer has to notice a format it does not know.

## 6. Old data is deleted

**Change.** `RetentionJob` deletes in small batches with `FOR UPDATE SKIP LOCKED`.

- *Why batches?* One huge delete holds locks and one long transaction. Small ones let other work through.
- *Why must the inbox be kept for 7 days?* It recognises repeated Kafka messages, and Kafka can repeat one for as long as it keeps it.

## 7. Members, and two admins removing each other

**Problem.** Two admins remove each other in the same moment. Each transaction counts two admins, so both
are allowed, and the workspace has none left. This is a **race condition** (write skew).

**Change.** `MembershipService.lock` locks the workspace row first, so the second request waits. Then it checks the
caller's role again, finds that they are no longer admin, and refuses.

**Test.** `MembershipIT.twoAdminsRemovingEachOtherAtOnceLeaveOne`.

- *Why check the role again?* The first check happened before waiting for the lock. The answer may have changed.
- *What else would work?* `SERIALIZABLE` isolation, with a retry when PostgreSQL aborts one of them.

## 8. History of every attempt

**Change.** `AttemptHistory` builds it from the audit events instead of a new table.

- *Why no new table?* The events already hold every start and end, written in the same transaction as the change. A second copy could disagree with the first.
- *When would you add one?* When you need to search attempts across many runs.

## 9. A trace from the click to the worker

**Problem.** A request saves a run and ends. A worker picks the task up later, maybe on another machine. The
two had different trace ids, so you could not see them together.

**Change.** The run stores the `traceparent` of the request. `RunTracing.inSpan` starts the worker's span with
that value as its parent.

**Test.** `TracingIT` starts a real Jaeger, sends one request, and reads the trace back.

- *What is in a `traceparent`?* Version, trace id, id of the parent span, and flags: `00-<trace>-<span>-01`.
- *Why not a thread-local?* The worker runs in another transaction, often in another process. Only the database is shared.

## 10. Each tool gets only its own key

**Problem.** Every tool could read the email key. That breaks **least privilege**.

**Change.** A tool declares its credentials. `ToolCredentials` checks them at startup, and the worker passes
only those to the tool.

- *Does this stop a malicious tool?* No, it runs in the same process. It stops mistakes and leaks. Real isolation needs a separate process.

## 11. A model that obeys the attacker

**Problem.** No prompt can guarantee that a model ignores instructions hidden in a text.

**Change.** `PromptInjectionIT` uses a model that does what the text says. The checks after the model still hold:
unknown tools are refused, a proposal is only a draft, and sending needs approval from someone who did not start the run.

- *So what protects you?* The model has no rights. It only suggests, and normal code and people decide.

## 12. Two races and a wrong answer

| Race | Fix |
|---|---|
| 40 login guesses at once all passed the check before the first failure was counted | Count the attempt first, take it back on success (`LoginThrottle.tryStart`) |
| Two publishers sent events of one run in the wrong order | An advisory lock, so one publishes at a time |
| A key reused for another workflow silently returned the wrong run (not a race, but the same API) | 409 |

- *What do the first two share?* "Check, then act" with a gap in between. Close the gap: act first, or hold a lock.

## Be ready to say this honestly

- These fixes were written with an AI assistant. Say so if asked, then show that you can explain and change them.
- The real AI model and the real email service have not been tried yet.
- To practise: delete the approval check in section 1, run its test, watch it fail, and write the check back yourself.
