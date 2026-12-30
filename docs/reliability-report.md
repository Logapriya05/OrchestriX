# Reliability results, 30 December 2026

What happened when OrchestriX ran for two hours under a fixed load while a worker, the database, the AI service and the email service failed on purpose, and when it was restored from a
backup and updated while workflows ran. **Tested under simulated load and failures on one machine.** Nobody has used OrchestriX in production, and it is not highly available.

The targets and what each one means were written down before the tests: [operations-targets.md](operations-targets.md).

## Result against the targets

| | Target | Measured | |
|---|---|---|---|
| **T1 Start** | 99% of runs start within 5 s, faults included | **98.24%.** 711 of 40,442 runs started later. All 711 were accepted in the first 46 s after the 90 s database outage | **Missed** |
| | Outside that outage: accepted before 16:55:17 or from 16:57:50 | All 39,582 runs within 0.71 s | |
| **T2 API** | 99.9% of requests without a server error, outside the two minutes after a fault | No server error in about 41,000 requests. During the database outage: 425 answers with 503; 6 of them were AI proposals, which the client does not repeat. **Requests without any answer were not recorded** (see below), except for starts, where there was none | Met for server errors, **not proven** for missing answers |
| **T3 Safety** | Every accepted run ends, no attempt starts twice | 40,442 of 40,442 runs completed, 25 of them after a person's retry; 153,266 attempts, none started twice | Met |
| **T4 Lost worker** | Interrupted tasks start again within 45 s | 32.5 s. Only **one** task was interrupted, so this is a single measurement and not proof that recovery is always this fast | Met once |
| **T5 Database** | Workers start tasks within 30 s after it is back | 4.6 s. The API answered after 8.7 s | Met |
| **T6 Restore** | Ready within 10 minutes, equal to the backup | 22.2 s for 473 MB, all 18 tables equal | Met |
| **T7 Leaks and slowdown** | No steady growth, at most 20% slower | 95th percentile of a standard run: 0.483 s in the first quiet half hour, 0.479 s in the last. Heap, threads, connections, open files and memory of the process stayed level after the outage. Two hours cannot rule out a slow leak | Met for two hours |

**About the miss.** T1 counts every run, also those during faults, and that is why it was missed. In 90 seconds without a database nothing can start. When it came back, about 570 runs were accepted within seven seconds, and
three workers needed about 45 s to catch up, while new runs kept coming. The target is not changed afterwards. More worker slots would shorten the queue, but not the outage.

## The long test

- 4 vCPU, 16 GB. One API process, three workers with four slots each, PostgreSQL 16, Prometheus, and a local stand-in for the AI and email providers.
- 16:07:17 to 18:07:17 UTC, 337 runs a minute: 36,001 standard runs, 3,601 slow ones, 720 with an email and an approval, 120 by a schedule.
- The number of runs is exactly what the clock of the test asked for, each with its own key, and the schedule fired once in each of the 120 minutes. So no accepted run is missing and none exists twice.
- 115 attempts were repeats. Each one follows a recorded reason: 5 leases that ran out and 110 email errors. No task started before the tasks it depends on had ended.

| Fault (UTC) | What was seen | Alerts | Recovery |
|---|---|---|---|
| 16:44:17 a worker is killed (`SIGKILL`) | Its one running task waited for its lease (30 s) | `LeasesExpired` after 38 s, `OrchestrixDown` after 68 s | The task started again on another worker after 32.5 s. No run failed |
| 16:55:17 PostgreSQL is killed for 90 s | 425 requests answered with 503. 6 AI proposals were lost to the client, which does not repeat them. 4 tasks were interrupted | `OrchestrixDown` for three processes after 78 s and for the fourth after 88 s, `LeasesExpired` from 16:56:55 to 17:06:55, `RunsStartLate` from 16:59 to 17:07. **`ApiErrors` stayed silent, which was a defect** (6 below) | First task 4.6 s after the database answered, the queue was empty about 45 s later. No run failed |
| 17:04:17 the AI service takes 40 s for 4.8 min | 13 calls ended with `TIMEOUT`, and 22 were refused at once (`CIRCUIT_OPEN`) because the breaker had opened | `AiProviderPaused` | Normal once the service was fast again. Workflows were not affected |
| 17:15:17 the email service takes 12 s for 4.8 min | 25 of 720 email runs used up their 5 attempts and failed (`PROVIDER_UNAVAILABLE`) | **None.** Nothing alerts on failed runs | A person pressed Retry (here: the script). All 25 completed with the same key. So failed runs are recorded, but nobody is told about them: detection is incomplete. The provider had received all 25 emails before, and a real provider would recognise the key |

Two things the numbers do not show at once:

- **After the outage the API kept about 225 threads instead of 40,** and its lowest heap was about 85 MB instead of 55. All 200 request threads had been waiting for the database. A steady load
  keeps them in use, so the server does not remove them. Memory of the process went from 537 to 642 MB at the outage and was 657 MB
  at the end, and up to 560 files were open for a moment, then about 30 again. Heap and threads did not grow after that. This looks like a step and not a leak, but two hours cannot rule out a slow one.
- **The email service had accepted the 25 emails.** To OrchestriX a slow answer looks like no answer. This is why a retry must use the same key.

## Incident report: 90 seconds without a database

Written like a report after a real incident. It was caused on purpose.

| | |
|---|---|
| **Impact** | For about 96 s no run was accepted and no task started. 711 runs started more than 5 s late, the slowest 31 s after it was accepted. No accepted run was lost, repeated or left without an end |
| **Detection** | `OrchestrixDown` fired 78 s after the start, for three of four processes at once and for the fourth ten seconds later. That pattern means the database, not the processes |

| Time (UTC) | |
|---|---|
| 16:55:17 | PostgreSQL is killed. Four tasks are running |
| 16:55:30 | First measurement without an answer. Readiness is `DOWN` |
| 16:56:35 | The alert fires after its waiting time of one minute |
| 16:56:48 | PostgreSQL answers again |
| 16:56:53 | A worker starts the first task. The four interrupted leases are found |
| 16:56:55 | The alert clears for the workers, ten seconds later for the API |
| 16:57:39 | The last run is accepted that will start late |
| 16:59 to 17:07 | `RunsStartLate` fires, because it looks at the last 10 minutes |

- **What went well:** no manual step was needed. Clients that repeated a start with the same key got one run.
- **What went badly:** `ApiErrors` stayed silent. `OrchestrixDown` came after 78 s of a 90 s outage. A shorter waiting time would also fire for a restart that takes a few seconds, so it stays.
- **What stays open:** PostgreSQL is a single point of failure, and nobody is told: the alert is only visible in Prometheus.

## Defects that this round found

| | Defect | Correction |
|---|---|---|
| 1 | About every second AI call failed after a few milliseconds and was recorded as `TIMEOUT`, because the server had closed the idle connection and a repeat is not allowed | ADR-051. Found in a short trial run, corrected before the long test |
| 2 | A schedule whose fire time had already run was tried again at every poll and never moved on | `ScheduleFirer`, `ScheduleIT` |
| 3 | Checking, publishing and schedule changes had no limit per workspace | `WorkspaceRateLimits`, `WorkspaceLimitsIT` |
| 4 | The page had no Content-Security-Policy | `SecurityConfig`, `ThreatModelIT` |
| 5 | A deadlock or lock conflict in the database was answered with 500 instead of 409 | `GlobalExceptionHandler`, `GlobalExceptionHandlerTest` |
| 6 | The alert `ApiErrors` stayed silent after 425 server errors. While the database was away the metrics could not be read, so the counter for status 503 appeared later with the value 425 and then stood still. `increase()` compares two values and saw no change | A counter of all server errors that exists from the start of the process (`OrchestrixMetrics`, `ObservabilityIT`), and an ordinary `increase()` over it. `alerts.test.yml` checks an outage, a gap in the measurements, a restart, old errors and no requests. It fired in [a repeated run](#a-shorter-run-with-the-corrected-code) |

1 and 6 were found by running the system, not by its tests. 2 to 5 come from an independent review before the tests. Each of the six has a test that fails without the correction.

## Backup and restore

`scripts/restore-test.sh`, on the database of the long test, while runs were active.

| | |
|---|---|
| Backup with `pg_dump`, and a checksum of each table from the same snapshot | 7.0 s, 31 MB for a database of 473 MB |
| Database deleted, new one created, `pg_restore` | 8.7 s |
| Until the application answered `UP`, with the comparison in between | **22.2 s** |
| Tables equal to the moment of the backup | 18 of 18 |
| Written after the backup, so lost | 353 runs with 1,412 tasks |
| After the restore | Runs that were open in the backup completed, and 50 new runs worked |

A backup protects only what was written before it. How much may be lost depends on how often one is made; there is no automatic backup in this project.

## Update and back, while workflows run

The same load, starting on release `v0.1.0` (Spring Boot 3.5, database schema 11). One process after the other was stopped with `SIGTERM` and started in the other version: first the workers, then the API.
In between, old and new workers shared one queue.

| Step | Schema | Workers: stop, then ready | API: not reachable |
|---|---|---|---|
| `v0.1.0` to this version | 11 to 12, by the first new worker | 0.6 to 4.2 s, then 15 to 21 s | about 14 s |
| Back to `v0.1.0` | stays 12 | 0.6 to 3.8 s, then 17 to 18 s | about 13 s |
| To this version again | stays 12 | 2.5 to 4.3 s, then 16 s | about 17 s |

- **All 3,618 runs completed. No task had to be repeated,** because a worker that is asked to stop finishes its tasks first. The slowest run started 2.1 s after it was accepted.
- **This was not an update without interruption.** There is only one API process here, so it was away three times and 1,289 requests got no answer. 199 starts were repeated by the client with the same key, the slowest took 17.8 s, and each gave one run. 3 AI
  proposals were not repeated and not made.
- **Going back needs one setting,** because the older version does not know the newer schema: [runbook](runbook.md#going-back-to-an-older-version). The schema itself is not taken back. This works because each migration
  after `v0.1.0` only adds something.

## A shorter run with the corrected code

The new counter for `ApiErrors` came after the two-hour test, so the same four faults ran once more for 12 minutes, with the corrected script and the final application code.

- **`ApiErrors` fired** 79 s after the database was back, with 427 server errors.
- **Every request got an answer.** The script counted 0 requests without one in the whole run, also during the outage, and no server error outside it. This is evidence for 12 minutes, not for the two hours above.
- All 4,047 runs completed, 2 of them after a person's retry. 15,345 attempts, none started twice. The interrupted task of the killed worker started again after 31.3 s, a second measurement for T4. Workers started
  tasks 4.6 s after the database was back.
- Only 81% of the runs started within 5 s, because 90 s are a large part of 12 minutes. One run, accepted at the moment the database was killed, started 96 s later. This run does not judge T1.

## What was wrong with the test itself

- **The script stopped at its last step.** The load, the faults and the measurements ran as planned, but the list of 40,000 runs did not fit into a buffer, so the script could not write its summary. The results
  above were then calculated from the same database and from the stored Prometheus data. What only the script knew was lost: the number of requests without any answer, and the number of requests that the email
  stand-in received in total. For the starts the first can still be seen, because a repeated start is at least one second late: outside the outage there was none. The script now saves these numbers first.
- **One check was wrong.** It compared two times and reported one task as started 0.6 ms before the task it depends on had ended. The order of the events in the audit trail shows that it was not: a claim is dated with the
  moment it began to look for work. The check now uses the order of the events. It finds 0 of 148,805.
- **Other work ran on the same machine** between 17:22 and 17:35 UTC (a build and tests). It is outside both quiet half hours, and no run in it started later than 0.71 s.

## What this does not show

Weeks of running, several machines, failover, real users, or the real AI and email services under failure. See
[what these tests cannot show](operations-targets.md#what-these-tests-cannot-show).

## Run it again

```bash
cd backend && ./mvnw package -DskipTests && cd ..
node scripts/reliability-test.mjs endurance --jar backend/target/orchestrix-backend-0.1.0-SNAPSHOT.jar --minutes 120
scripts/restore-test.sh backend/target/orchestrix-backend-0.1.0-SNAPSHOT.jar
node scripts/reliability-test.mjs upgrade --jar NEW.jar --old-jar OLD.jar     # removes the database of the test before
```
