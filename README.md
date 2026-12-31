# OrchestriX

[![CI](https://github.com/logapriya05/orchestrix/actions/workflows/ci.yml/badge.svg)](https://github.com/logapriya05/orchestrix/actions/workflows/ci.yml)

**A workflow engine that keeps the progress of a run when a worker process dies.** You define a workflow as a graph of tasks. Workers run
the tasks, retry failures, and wait for a person before sensitive steps. AI can draft a workflow, but only a person can publish it.

**Java 21 · Spring Boot 4.2 · PostgreSQL 16 · React 19 + TypeScript · Docker · GitHub Actions**, and optional Kafka

**[Open the live demo](https://orchestrix-demo.onrender.com)** and sign in as `admin@demo.local` with password `orchestrix-demo`. It runs on
a free host that sleeps when idle, so the first visit can take over a minute.

[![Worker 2 is killed while it runs a task, and worker 1 finishes that task](docs/demo/worker-crash-recovery.gif)](docs/demo/worker-crash-recovery.mp4)

*Three workers share 32 tasks and one of them is killed with `SIGKILL`. Its claim on the task runs out, another worker takes over, and all
32 tasks finish. The picture runs at double speed; [the full video](docs/demo/worker-crash-recovery.mp4) is uncut (74 seconds). [How it works](docs/crash-demo.md).*

## Architecture

```mermaid
flowchart LR
    UI["React UI"] -->|"REST + JWT"| API["API<br/>checks and starts runs"]
    API -->|"run, tasks, audit record<br/>in one transaction"| DB[("PostgreSQL<br/>source of truth")]
    W["Workers<br/>one or more processes"] -->|"claim with a lease,<br/>report the result"| DB
    DB -.->|"events"| K["Kafka<br/>optional"]
    K -.->|"task ready"| W
```

1. A start writes the run and its tasks to PostgreSQL in one transaction.
2. A worker claims a task for a limited time, its **lease**, and renews it while the task runs.
3. If the worker dies, the lease runs out, and another worker runs the task again.
4. If the first worker was only slow and reports later, its result is refused.

API and worker are the same Spring Boot application and can run as one process or as several. PostgreSQL is all they need.

**Kafka is optional and off by default.** It tells workers about ready tasks sooner. In a small local test this made one-step runs faster
(120 instead of 317 ms) but not four-step runs (364 instead of 348 ms), and a shorter polling interval helped both without a broker
([all numbers](DECISIONS.md#adr-013-kafka-as-an-optional-delivery-path-outbox-publisher--inbox)). It is here to show a safe event path, not because the engine needs it.

## Measured results

Simulated load and failures on one machine with 4 vCPUs. Nobody uses OrchestriX in production.

| Test | Result |
|---|---|
| Two hours of load, while a worker and the database were killed and the AI and email services were slow | All 40,442 accepted runs completed and no attempt started twice. 25 email runs needed an operator's retry |
| A worker is killed | Another one takes over its task after 8 to 11 s, with a lease of 8 s. The default lease is 30 s |
| 2,000 runs of 4 small tasks started at once, one worker process | 4,062 and 4,358 runs per minute |
| Restore of a 473 MB backup | 22 s, every table equal to the backup |
| Two API containers behind nginx, one killed and later the other one stopped | All 334 accepted runs were stored once and completed. 2 starts failed first and worked when repeated |

**Not everything went well.** One target of seven was missed: 98.2% of the runs started within 5 s, not 99%, because the database was away
for 90 s. Another one is only partly proven, because requests without any answer were not recorded in those two hours. During an update the
single API process is away for about 10 to 15 s.

[Reliability report](docs/reliability-report.md) with an incident report and the defects it found ·
[Two API containers](docs/multi-instance-test.md) · [Load test](docs/load-test.md) with the bottlenecks and their fixes

## How it handles the hard parts

| Problem | Approach |
|---|---|
| Two workers want the same task | One `UPDATE` claims it and checks its status again, so only one succeeds. `FOR UPDATE SKIP LOCKED` lets the other worker take a different task instead of waiting |
| A worker dies during a task | Its lease expires, and another worker runs the task again, unless the task is unsafe to repeat; then a person decides |
| A slow worker reports after losing its task | The result is refused, because the worker and attempt number no longer match |
| Someone tries to approve a run that they started, wrote, published, scheduled, or retried after a rejection | Refused by the backend, whatever their role |
| Somebody copied the token of a user who signed out | Refused on every node, because each request checks the session in PostgreSQL |
| The process dies between saving state and publishing an event | Both are written in one transaction (outbox), and consumers ignore repeated events (inbox) |
| An email could be sent twice after a crash | A delivery record and the provider's idempotency key stop the second send. Tested against a stand-in for Resend, not with the real service |
| AI suggests something unsafe | It passes the same validation as a hand-written workflow, and becomes a draft that a person must publish |

Tasks that are safe to repeat run **at least once**, not exactly once: one interrupted by a crash starts again, but only one result is recorded.

## Try it in two minutes

1. Open the [live demo](https://orchestrix-demo.onrender.com) and sign in as `admin@demo.local` with password `orchestrix-demo`.
2. Run **Weather alert with approval**. One task fails twice and is retried, then the run waits for you.
3. You cannot approve a run you started, so press **Continue as member@demo.local**, then **Approve**. Read the timeline of the run.
4. Run **Provider outage**, which always fails, then retry it from **Operations**.

The demo is shared, so please do not enter anything private. It can be older than this code ([what it runs](docs/known-limitations.md#simplifications-in-the-mvp)).

![A run waiting for approval, with its flow, tasks and timeline](docs/screenshots/execution-waiting-approval.png)

More pictures: [workflow](docs/screenshots/workflow-detail.png), [schedules](docs/screenshots/schedules.png), [AI proposals](docs/screenshots/ai-proposals.png), [operations](docs/screenshots/operations.png), [Grafana](docs/screenshots/grafana-operations.png)

## Run it locally

You need Docker Desktop (or Docker with Compose). This builds the application and starts it with PostgreSQL:

```bash
cp .env.example .env                      # then set ORCHESTRIX_DB_PASSWORD in it, letters and digits only
docker compose --profile app up --build   # -> http://localhost:8080
```

Choose **Create an account**; you become the ADMIN of your own workspace. `docker compose --profile app down` stops it, and with `-v` it also deletes the data.

### Demo accounts

The scripts and the API examples need three demo accounts. Their password is public, so they are off by default:
[how to switch them on](docs/setup.md#demo-accounts). [Setup in detail](docs/setup.md) also covers development with Maven and npm, older database volumes and all test commands.
[Hosting your own demo](docs/deployment.md) is free on Render and Neon.

## Tests

- **Backend:** 412 tests on 31 December 2026, 116 unit and 296 integration tests. The integration tests start real PostgreSQL and Kafka containers and cover
  workers racing for a task, expired leases, late results, repeated events, approvals, sessions and access across workspaces.
- **Frontend:** 14 unit tests and 7 browser tests with Playwright.
- **CI** runs all of them on each pull request and on `main`, and also the worker crash, the two API containers with Kafka, the alert rules and a scan for known vulnerabilities.

```bash
cd backend && ./mvnw verify               # needs Docker; without it the integration tests are skipped
cd frontend && npm install && npm test
```

## Known limitations

This is a portfolio project, not a production system. The gaps that matter most:

- **Approvals:** the rule checks accounts, not people. Someone with two accounts can approve their own run.
- **One machine:** several machines and failover of PostgreSQL were never tested. PostgreSQL is a single point of failure.
- **Real services:** one real email was sent through Resend and arrived (30 December 2026, commit `3aad1f9`). Its failures and retries were tested only against a stand-in.
- **AI:** the Claude adapter was tested against a local mock, never the real API. The default provider is a deterministic fake.
- **Accounts:** email addresses are not verified and there is no password reset.
- **Kafka:** if the broker cannot be reached, the event publisher keeps a database connection busy for up to 60 s per try.
- **Dependencies:** the last scan of the application found no known vulnerabilities, but the Java base image has some ([details](docs/known-limitations.md#dependencies-and-known-vulnerabilities)).
- **Release `v0.1.0`:** cancelling a run could be refused while many short tasks were being claimed. It is [corrected in this version](docs/known-limitations.md#fixed-after-v010-cancelling-could-fail-while-many-short-tasks-were-being-claimed), not in that release.

[The full list](docs/known-limitations.md)

## Documentation

| | |
|---|---|
| Understand it | [Architecture](docs/architecture.md) · [Design decisions](DECISIONS.md) · [Threat model](docs/threat-model.md) · [What happens when something fails](docs/failure-modes.md) |
| Use it | [Features and optional parts](docs/features.md) (Kafka, a real AI model, real email, dashboards) · [API](docs/api-examples.md) · [Setup](docs/setup.md) · [Operator guide](docs/runbook.md) |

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
