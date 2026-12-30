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

An approval is a **limited approval control**. It refuses the person who started the run, and the latest person who retried it
after someone else's rejection (ADR-033). It checks nothing else about the approver, except that they are a member of the workspace. The
backend enforces this (`ExecutionEngine.decideApproval`, ADR-024), not only the page.

| Scenario | Current behaviour |
|---|---|
| The person who started a run approves it | Blocked, whatever their role |
| The latest person who retried a run after someone else's rejection approves it | Blocked, whatever their role |
| An earlier retrier approves it, after another operator has retried the run again | Allowed. Only the latest retrier is remembered |
| The workflow's author approves a run that someone else started | Allowed |
| An admin edits another person's schedule and approves the resulting run | Allowed. An operator can do the same |

**Remaining risk:** a person may approve the execution of content they wrote or changed, although they did not start the run.

- A scheduled run counts as started by the schedule's creator, whoever edited the schedule or published the version it runs.
- A schedule edit changes only the time, the time zone and on/off. The content comes from the published workflow version, and any
  member can publish a new version of any workflow in the workspace.
- An operator who retries a failed run may approve it, unless the run has a rejection by someone else and theirs is the latest retry (ADR-033).
- The run stores one retrier. Each operator retry replaces it, or clears it if nobody else ever rejected the run. So two operators together can
  lift the block on the first one. One person alone cannot, and the starter stays blocked.
- The check is per account. Someone with two accounts can approve their own run.
- The audit table records who published a version, who changed a schedule and who approved. The approval box and the run's
  timeline do not show the first two, so the approver gets no warning.

This is accepted for this MVP. Blocking authors and editors as well could leave a small team with nobody who may approve.

## Fixed after v0.1.0: cancelling could fail while many short tasks were being claimed

**Status.** Release `v0.1.0` (`87437c7`) has this defect. It was found on 28 December 2026 and corrected on 29 December 2026 in the code after that release (ADR-045).

**Cause.** To stop a run, the engine locked the run, read its tasks and marked the waiting ones CANCELLED. Workers claim tasks without taking the run lock, so a
claim could change a task between the read and the write. That undid the whole transaction as an optimistic-lock conflict. `ConcurrencyRetry` tries three
times in total, without waiting in between. With enough claims in a row, all three tries failed.

**Effect.** A cancel was refused with `409` ("The resource was changed by another request. Retry the operation.") and the run continued. A task's permanent failure could be lost
the same way, because it also has to stop the run: the task stayed RUNNING until its lease was recovered, and then ran again, timed out or became `OUTCOME_UNKNOWN`.
The new tests show that rejecting an approval, approval expiry, the run timeout and lease recovery could fail in the same way.

**Correction.** After the run lock, the engine now also locks the waiting tasks before it changes them. It waits for a claim that is already in progress, leaves that task RUNNING, and
cancels the rest. Claims that come later skip the locked tasks.

Measured over HTTP on one machine with the default settings, the same script against both versions, with the cancel sent right after the first task started:

| Case | Before (`2fdba53`) | After |
|---|---|---|
| 1 worker, 15 `text.transform` tasks: first cancel refused with this 409 | 45 of 50 | 0 of 50 |
| 1 worker, 25 `text.transform` tasks: first cancel refused | 99 of 100 | 0 of 100 |
| 3 workers, 25 `text.transform` tasks: first cancel refused | 51 of 60 | 0 of 60 |
| 1 worker, a permanent failure next to 24 `text.transform` tasks: failure lost | 44 of 60 | 0 of 60 |

These numbers describe the tested cases; they are not general failure rates. `StopWhileClaimingIT` covers the defect: it forces the order of the transactions, so it fails every time without the correction.

**What stays as it was.**

- A task that a worker has already claimed is not cancelled. It finishes, its result is recorded, and an effect outside the application is not undone (ADR-007).
- A cancel answers `409` when the run has already finished ("Execution is already COMPLETED").
- Stopping a run waits for claims that are in progress. A claim is one short transaction, but no lock timeout is set, so a worker process that freezes in the middle of one holds the stop up until PostgreSQL
  ends its connection. That was already so before the correction.
- Not tested: workers on several machines, and this race with a real Kafka broker. The claim made for a Kafka event is covered without a broker.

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
sets newer versions of Tomcat, Jackson, the PostgreSQL driver and OpenTelemetry, which leaves 24. A new scan on 29 December 2026 gave the same 24:

| Where | Reports | Why they remain |
|---|---|---|
| Spring Boot, Spring Framework, Spring Security | 11 | No free fix for these versions |
| Kafka client and its compression libraries | 12 | Not updated. Kafka is off by default and in the demo |
| Log4j API | 1 | Not updated |

One of the reports fixed this way could be used without signing in: a long `tracestate` header kept the CPU busy (CVE-2026-118259 in OpenTelemetry).

The sections below use these labels. A report means that a vulnerable version is present. It does not mean that the problem can be exploited here.

| Label | Meaning |
|---|---|
| VERIFIED | Seen in a scan, a local run, a log, or the source code and configuration of this project |
| CONDITIONAL | Possible only if the conditions named next to it are met. Not reproduced here |
| THEORETICAL | The affected code is called, but no way to give it harmful input was found |
| NOT REACHED | No use of the affected feature was found. This is not proof that no path exists |
| UNVERIFIED | Not checked, or not confirmed by an official source |

### The seven critical findings

Of the 24 remaining reports, 7 are rated critical. They were reviewed on 28 December 2026 for release `87437c7`. They are six different advisories,
because one is reported for two libraries. The library versions really are affected, so none of them is a false positive:

| # | Library | Advisory | About | Decision |
|---|---|---|---|---|
| 1 | spring-webmvc 6.2.19 | CVE-2026-47884 | XSLT views | Accepted as not applicable |
| 2 | spring-webmvc 6.2.19 | CVE-2026-47890 | View fragments sent as server-sent events (SSE) | Accepted as not applicable |
| 3 | spring-webmvc 6.2.19 | CVE-2026-59313 | SSE in functional routes | Accepted as not applicable |
| 4 | spring-boot-autoconfigure 3.5.16 | CVE-2026-59414 | A trailing slash can avoid a security rule | Accepted as not applicable |
| 5 | spring-boot-actuator-autoconfigure 3.5.16 | CVE-2026-59414 | The same advisory, second library | Accepted as not applicable |
| 6 | kafka-clients 3.9.2 | CVE-2026-111108 | Memory exhaustion of the broker from a false array length | Accepted residual risk |
| 7 | kafka-clients 3.9.2 | CVE-2026-111115 | Memory exhaustion of the broker from too many tagged fields | Accepted residual risk |

**Spring (1 to 5), NOT REACHED.** "Not applicable" means that the inspection did not find the affected feature in use:

- No XSLT view, no route that streams server-sent events and no functional route was found in the application.
- [CVE-2026-59414](https://spring.io/security/cve-2026-59414) is about rules built with `EndpointRequest` or `PathRequest`. `SecurityConfig` uses neither.
  It lists the public paths and requires sign-in for everything else. Requests without a token to protected paths with a trailing slash,
  such as `/actuator/env/` and `/api/v1/workflows/`, answered 401.

**Kafka (6 and 7).** [Kafka's own list](https://kafka.apache.org/community/cve-list/) describes both as attacks on the **broker**: a small request makes it run out of memory.
It does not describe an attack on a client, and none was shown here. That does not rule out a risk for the client, which was not tested separately. The scanner reports the
client library, which contains the same message classes:

- **Broker, CONDITIONAL.** The optional broker in `docker-compose.yml` is Kafka 3.9.2, an affected version. Any program that can connect to it may be able to
  stop it. It has no authentication and no rules about who may write to a topic. Its port is published on `127.0.0.1` only, which keeps other computers out
  but not the programs on this one ([limits](#the-compose-services-are-for-this-computer-only)). Use it only for local development.
- **Client, accepted residual risk, not proven safe.** The library is part of the built application. With Kafka off, the affected classes were not loaded in a local run. With Kafka
  on they were.
- Before Kafka is switched on with a broker that is publicly reachable or not trusted, both advisories must be assessed again. In any
  deployment, use a trusted broker and restrict network access to it.

### The other reports

The other 17 application reports (6 high, 10 medium, 1 low) were assessed one by one on 28 December 2026 and checked again on 29 December. The second check corrected two
earlier results: the Spring Security advisory, and LZ4, where most reports are not reached even with Kafka on.

| Reports | Label | Result |
|---|---|---|
| Spring, 6 | NOT REACHED | No use of the affected features was found. This includes the 2 reports for CVE-2026-59276, explained below |
| Log4j API, 1 (CVE-2026-49844) | NOT REACHED | No use of the affected JSON output was found |
| `lz4-java` 1.10.1, 4 (CVE-2026-106449, -106450, -106452, -106453) | NOT REACHED | They are in classes of the library that the Kafka client does not use |
| `lz4-java`, 1 (CVE-2026-59949) | THEORETICAL | Kafka calls the affected checksum code, but works out the ranges itself |
| `lz4-java`, 1 (CVE-2026-106451, high) | CONDITIONAL | Needs Kafka on, LZ4 in use, and a hostile user on the same machine who shares the folder for temporary files |
| `snappy-java` 1.1.10.5, 1 (CVE-2026-108106, high) | CONDITIONAL | Needs Kafka on and someone who can write to the topic. The Kafka client unpacks Snappy messages with `SnappyInputStream`. A small harmful message can ask for up to 2 GB of memory there |
| `snappy-java`, 1 (CVE-2026-116590) | THEORETICAL | Kafka calls the affected method, but sets the ranges itself |
| `snappy-java`, 2 (CVE-2026-93451, -93452, high) | NOT REACHED | Kafka does not call the affected methods |

The application sends its own events without compression, and no compression class was loaded in the local run with Kafka on. That does not protect it:
whoever writes a message chooses its compression.

**The Spring Security timing advisory.** [CVE-2026-59276](https://spring.io/security/cve-2026-59276) (medium) is about secrets compared in a way that is not constant-time. An earlier version
of this page said that it could not be ruled out. The official list names `DigestAuthenticationFilter`, `KeyBasedPersistenceTokenService`,
`BalloonHashingPassword4jPasswordEncoder`, `Pbkdf2Password4jPasswordEncoder` and `InMemoryOAuth2AuthorizationService`. This application configures none of
them: it checks signed JWTs and stores passwords with `BCryptPasswordEncoder`. The version is affected, the parts are NOT REACHED.

### Advisories that the scanner misses

Trivy did not report 24 advisories that spring.io lists for the versions used here. "Affected version" and "reachable" are different questions:

- **[CVE-2026-59413](https://spring.io/security/cve-2026-59413)** (medium). **VERIFIED: affected version. A workaround in the application refuses the tested requests. The library itself is not fixed.**
  A query parameter named `path` can replace the part of an actuator address that a security rule relies on. Spring Boot remains at 3.5.16 and has not been upgraded. The free fixes are only in 4.0.10 and 4.1.3.
  - **Before the workaround**, in a local run without a token, on the public address `/actuator/health/liveness`: `path=readiness` returned HTTP 200 with status UP, `path=db` and `path=diskSpace` returned 404.
    No component details were revealed in these requests, because `show-details: never` makes Spring Boot return only the overall status and the status of a group.
  - **Workaround**, merged on 30 December 2026 as `d12f2512` ([PR 41](https://github.com/Logapriya05/OrchestriX/pull/41)): the first rule in `SecurityConfig` refuses every request under `/actuator/health` that has a `path` parameter, with 401 without a token and 403 with one.
    `HealthPathOverrideIT` tests this with component details switched on and a group that is not public. `show-details: never` stays as a second layer.
  - **Checked on the hosted demo**, which deployed `d12f2512` successfully on the same day: ordinary requests to the health, liveness and readiness addresses returned 200 with status UP.
    Nine requests with a `path` parameter returned 401 without a token and 403 with one. The public answers contained the overall status and the names of the two public groups, but no component details.
  - **Limits:** only these requests were tested on the demo, and the Render dashboard and logs were not inspected. This does not prove that the application is safe for production. The rule covers the health endpoint only,
    so another public actuator endpoint with a path parameter would need its own check. The rule can be removed after an upgrade to a Spring Boot version with the fix.
- **CONDITIONAL: four advisories about message headers in Spring Kafka 3.3.16.** They need Kafka on and someone who can write to the topic. Then a harmful header can make the consumer
  run out of memory ([CVE-2026-59406](https://spring.io/security/cve-2026-59406)), stop it again after every restart ([CVE-2026-59432](https://spring.io/security/cve-2026-59432)),
  make it look up a host name ([CVE-2026-59278](https://spring.io/security/cve-2026-59278)) or make it load a class ([CVE-2026-59401](https://spring.io/security/cve-2026-59401)).
  `TaskEventConsumer` uses `@KafkaListener` with the affected default header mapper. None of this was reproduced. The free fixes are only in Spring Kafka 4.
  If only the consumer stops, tasks still run through the PostgreSQL poller. But the consumer shares one process with the rest of the node, so running out of memory or threads can affect that whole node.
- **NOT REACHED: the other 19**, in Spring Boot, Spring Framework, Spring Security, Spring Data JPA and Spring Kafka. No use of the affected features was found.
- **NOT REACHED: [CVE-2026-59378](https://spring.io/security/cve-2026-59378)** (high), read on spring.io later and not counted in the 24. It needs Jersey, which this application does not use.
- **UNVERIFIED: 19 more advisory numbers** that were found on pages of third parties and not assessed, and `zstd-jni` 1.5.6-4. It contains zstd 1.5.6, a version affected by CVE-2026-124851, but no official
  statement about `zstd-jni` itself was found.

This list may be incomplete.

**What Kafka adds.** Kafka is off by default and in the hosted demo. When it is on, anyone who can write to the topic can try the Snappy and Spring Kafka problems above. A port on
`127.0.0.1` is not a sign-in and does not decide who may write to a topic. Use a broker with authentication and restricted write access for anything other than local development.

### Java itself (CVE-2026-114938)

This is a memory error in Java's Base64 decoder. According to [Eclipse Temurin](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell), an attacker without an account may be able to run code
through it, on x64 processors with AVX-512 VBMI. Java 17 and later is affected, and the fix for Java 21 is 21.0.13.1. Trivy does not report it for this image. Java versions, as of 29 December 2026:

| Where | Java | State |
|---|---|---|
| Image built from the `Dockerfile` in CI and locally | 21.0.13.1 | Fixed version, VERIFIED |
| Hosted demo on Render, commit `4d7af21` | 21.0.13.1 | Fixed version, VERIFIED by the owner in the startup log |
| CI test machines | 21.0.13+2 | Reported affected. They handle only test data of this project |
| Maven build stage of the `Dockerfile` | 21.0.12.1 | Reported affected. It is not part of the final image |
| Optional Kafka image `apache/kafka:3.9.2` in Compose | 21.0.10 | Reported affected. Local development only |
| The developer's laptop, Temurin installation | 21.0.13.1 | Fixed version, VERIFIED on 30 December 2026 |
| The developer's laptop, second Java installation | Not recorded here | Not assessed, UNVERIFIED |

Which of these machines have an affected processor was not checked. To run the backend outside Docker, use Java 21.0.13.1 or newer (`java -version`).

### The Java base image

The scan of `eclipse-temurin:21-jre` gives 240 reports: 11 high, 217 medium and 12 low, none critical. The same problem is counted once for every installed package it is in,
so OpenSSL alone turns 15 advisories into 45 reports.

- **The 11 high reports.** 5 are in `pebble`, a program of the image that the start command never runs. The other 6 need an attacker who already runs code inside the container. For all 11
  a fixed version is listed.
- **The 229 medium and low reports** are 98 different advisories in 22 source packages. They were sorted one advisory at a time on 29 December 2026, from the descriptions in the scanner's
  database. For 152 reports a fixed version exists, for 77 it does not.

| Medium and low | Reports | Advisories |
|---|---|---|
| Installed, but no use by the running application was found | 169 | 84 |
| In the C library (glibc), which Java loads. CONDITIONAL: the conditions of the advisories were not observed in two local runs | 40 | 10 |
| Need an attacker who already runs code inside the container | 20 | 4 |

In two local runs, with Kafka off and on, Java loaded only glibc from the packages of the image. **Not loaded in a test does not mean safe:** the runs did not cover every possible path. The image is not free of vulnerabilities.

**Why it was not changed.** On 28 and 29 December 2026 the tag pointed to the same image, so building again would have changed nothing. Running `apt-get upgrade` in the `Dockerfile`, or
moving to Alpine or another Ubuntu version, would need its own compatibility tests.

### Decisions about updates

As of 29 December 2026:

- No dependency upgrade and no change of the base image is approved.
- The move to Spring Boot 4 is a separate project. 13 of the 24 application reports need it: 11 for Spring and 2 for the Kafka client.
- Updates of `snappy-java`, `lz4-java` and Log4j are possible without it and would remove the other 11. They are optional and deferred.

The risks above therefore remain. Assess the Kafka reports again before Kafka is used with a broker that is public or not trusted.

### What was not checked

This is not a clean security scan and not a complete security audit.

- **The other container images were scanned on 29 December 2026, but their reports were not assessed one by one.** A scan only lists known problems and does not show that an image is safe. The critical ones are part of the totals:

  | Image in Compose | Reports | Critical |
  |---|---|---|
  | `postgres:16-alpine` | 79 | 1 |
  | `apache/kafka:3.9.2` | 284 | 11 |
  | `prom/prometheus:v3.5.0` | 271 | 5 |
  | `grafana/grafana:12.1.1` | 592 | 15 |
  | `jaegertracing/all-in-one:1.76.0` | 259 | 5 |

- The image built from this repository's `Dockerfile` was scanned: the 24 application reports and the 240 of the base image. The image running on Render was not scanned, and its digest was not checked independently.
- No exploit was attempted in this review. Its only security probes were the limited local, unauthenticated checks for CVE-2026-59413 and CVE-2026-59414 described above. The tests and live requests for the CVE-2026-59413 workaround came later. The review read advisories, source code and configuration, and checked in two local runs which classes and system libraries were loaded. This
  does not prove that no other path exists.
- The DNS settings of the Render host, which at least one glibc advisory depends on, were not checked.
- The real AI and email providers were not involved.
- Some advisories were not compared with an official source. For the 98 of the base image, the scanner's database was used.
- No dependency was upgraded during the review.
- The scan is a snapshot. Nothing repeats it automatically.

Review the decisions again if an affected feature comes into use, if Kafka is switched on in an untrusted environment, or if a new assessment finds a way to exploit one.

## The Compose services are for this computer only

Until 29 December 2026, `docker-compose.yml` published every port on all network interfaces. The PostgreSQL superuser and the Grafana admin had public default
passwords. Release `v0.1.0` still does this. Now every port is published on `127.0.0.1`, the database password has no default, and Grafana has no accounts (ADR-047). What remains:

- **Every program on this computer can connect to Kafka, Prometheus, Grafana (read-only) and Jaeger.** They ask for no sign-in and use no encryption. PostgreSQL asks for the password.
- **A backend started with Maven listens on all network interfaces**, because that is Spring Boot's default and Compose has no part in it. Its API asks for a
  sign-in, but `/actuator/prometheus` does not. On an untrusted network, set `SERVER_ADDRESS=127.0.0.1`. On Linux, Prometheus in Docker then cannot read its metrics.
- **An older database volume keeps the old password** until you change it ([how](runbook.md#a-database-volume-with-the-old-password)). Containers
  created before the change also keep their open ports until `docker compose up -d` creates them again.
- **Docker Engine older than 28.0.0** let computers on the same local network reach ports published on `127.0.0.1`
  ([Docker's warning](https://docs.docker.com/engine/network/port-publishing/)). Use 28.0.0 or newer.
- **The application and the Flyway migrations use the superuser account.** There is no separate account with fewer rights.
- **Prometheus does not find the Compose app container by itself on Linux.** Change the target in `observability/prometheus.yml` to `app:8080`, restart Prometheus with
  `docker compose --profile observability restart prometheus`, and check on http://localhost:9090/targets that the target becomes UP.
- **The networking between containers, and between containers and the host, was tested on Linux only.** Docker Desktop on Windows was not tested, so nothing here says that it works there.

The hosted demo does not use Compose.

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
- **Overruling a rejection needs another person.** After an operator retries a run that someone else rejected, that operator cannot approve it. Another member who did not start the run has to. If another operator retries it later, the block moves to them ([details](#the-approval-rule-is-a-limited-control)).
- **A failed step that is not safe to repeat needs a person** (`OUTCOME_UNKNOWN`); the engine cannot ask the outside system.
- **An unsafe tool must not report a temporary error after it may have acted.** After a crash, a timeout or a lost lease the engine does not repeat a tool that is
  marked unsafe. But if the tool itself throws a `ToolException` marked retryable, the task is retried, whatever the mark says. No current tool
  does this: `notify.mock`, the only unsafe one, reports only permanent errors. It is a trap for future tools.
- **A worker that lost its lease can still start an external call.** If a worker is paused after it claimed a task but before it calls the tool, and wakes up after its lease
  has expired and the task was recovered, it still calls the tool. The lease is not checked again at that point, and a check would only make the gap smaller. PostgreSQL refuses the late
  result, but it cannot undo a call that has already started: the lease protects the stored state, not external systems.
  - *Tested* with test tools and a frozen worker process, with a lease of 3 s. A task that is safe to repeat had two effects, one from each worker. A task that is not safe to repeat had its effect
    shortly after its run had already failed with `OUTCOME_UNKNOWN`. So a person who checks the outside system at once can see "nothing happened" too early.
  - It needs a worker that is paused for longer than its lease. Tasks that are safe to repeat still run at least once, not exactly once. Only the outside system can stop a
    repeat, by recognising the idempotency key that the tool sends.
- **A finished result can be lost when PostgreSQL is down, even for less than 30 s.** The tool may already have acted. The task is then recovered like that of a dead worker: it runs again, or
  ends as `OUTCOME_UNKNOWN` or `TIMED_OUT` ([failure modes](failure-modes.md)). There are two ways to lose it:
  - The outage is longer than the 30 s that a save waits for a database connection. Then the save fails.
  - The outage is shorter, but the lease expires meanwhile. When the database is back, the waiting save and the recovery job race. If recovery wins, the result is refused.
  - *Tested* on one machine with a lease of 6 s instead of 30 s, which makes the race more likely. In outages of about 3, 12 and 15 s, some results were lost and others were saved; in
    outages of 45 s, every result that had to be saved during the outage was lost. The race was not tested with the default lease of 30 s. A short outage does not always lose a result.
- **Limits on changes, runs and tool calls are per node and in memory.** A task that waits for a tool limit uses up an attempt.
- **Retention deletes for good.** There is no archive or export.
- **Tool credentials are per tool, not per workspace.** All workspaces use the same key for the same tool. The keys come from environment variables; there is no secrets manager.
- **A tool's code is trusted.** A tool receives only its own credentials, but it runs inside the server process, so this stops mistakes, not a malicious tool.
- **The audit trail does not record message texts**, only the fields each tool declares.
- **Tokens cannot be revoked** before they expire (8 h). Disabling a user or removing a membership does take effect immediately for all workspace calls.
- **JWT in sessionStorage** in the UI: simple, but readable by any script on the page if an XSS bug existed. The UI renders server data only as text.
- **Mixed clocks.** Some times come from the database clock, others from the clock of the node that does the work. These clocks must not drift
  apart much. Everything ran on one machine in the tests; clocks on several machines were never tested.

  | Time | Set with | Checked with |
  |---|---|---|
  | Lease expiry, also on renewal | Database | Database when expired leases are searched, then application before the task is recovered |
  | Next retry | Application | Database, when a task is claimed |
  | Run deadline | Application | Application (`DeadlineJob`) and database (when a task is claimed) |
  | Approval expiry | Application | Application |
  | Cron fire time | Application | Application |

  A wrong clock can make a retry, an expiry or a cron run early or late. For approvals and schedules, two nodes with different clocks can disagree about what is due.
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
- **A call that nobody finished counts at its highest price.** If the server stops during an AI call, or the database is down when the answer arrives, the reservation stays `PENDING` in `ai_requests` until the UTC day ends. The provider may have billed the call, so it is not released automatically. The same price is kept after a timeout, a refusal by the model, an interrupted request and an answer that could not be read.
- **The daily AI budget limits estimated cost, not the provider's bill.** A call is reserved at its highest estimated price before it starts, so parallel calls, also on several nodes, can no longer go over the budget together (ADR-048; release `v0.1.0` still allows it). What remains:
  - The highest price is an estimate and not a true maximum. With server-side fallbacks (on by default) Anthropic can bill more than one attempt, and the few tokens around the goal are not counted. Set a spending limit at the provider as well.
  - With an API key or token, one AI call is one HTTP request: the SDK's automatic retries are off, and the HTTP client below it may not repeat the request either (ADR-049). With an Anthropic profile or workload identity, the SDK can still send it a second time after a 401. Release `v0.1.0` has neither rule: it allows one automatic retry, and the HTTP client can repeat the request. After a lost connection, a second try that fails with another error would hide that the first one may have been billed. So a brief provider error is not tried again; the user sends the goal again, which is a new reservation.
  - An interrupted call or one that timed out closes the connection, but the provider may still finish and bill it.
  - Each workspace has its own budget. There is no limit for all workspaces together.
  - A call is refused if its highest price does not fit, although its real price might. A budget below the highest price of one call (about USD 0.09 to 0.11 with the default settings) allows no calls at all.
  - While nodes of an older version are still running, for example during an update, their calls are not reserved.
- **The public demo is shared.** Its accounts are public, visitors see each other's data and nothing resets it automatically. The free host sleeps when idle, so the first visit is slow.
- **Docker Compose**: the `db` and `kafka` services were run on Linux with a backend on the host, and the `db` service with the app in a container ([ports and limits](#the-compose-services-are-for-this-computer-only)). The `app` container cannot use the `kafka` service, because the broker tells its clients to connect to `localhost:9092`. That is why Compose does not pass the Kafka settings to that container (ADR-040). The settings check (`scripts/compose-env-test.mjs`) is evidence for the tested cases, not proof of production readiness; Docker Desktop on Windows was not tested.
