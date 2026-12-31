# Two API containers behind a load balancer

Two API containers, two worker containers, one PostgreSQL and one Kafka broker behind nginx, on **one machine**. The questions: does a node keep something that another node needs, do two nodes stay correct when
they act at the same moment, and what does a user notice when one API container goes away?

**This is not high availability.** The machine, nginx, PostgreSQL and Kafka are each a single point of failure.

Setup: [docker-compose.scale.yml](../docker-compose.scale.yml), [nginx.conf](../deploy/nginx.conf), decision ADR-054. Measured on 31 December 2026 in a cloud container with 4 vCPUs. The same test runs in CI.

## Shared state

For these checks the test talks to each API container directly, so it knows which one answers.

| Check | Result |
|---|---|
| A token from one container works on the other | Yes |
| Signing out on container 1 | Refused with 401 on both at once. Another session of the same person still works on both |
| Account disabled, or a new password | All old tokens are refused on both containers |
| Starter, author and publisher try to approve, each on a container that did not see their part | 403, 403, 403 |
| Rejected on container 1, retried by an operator, approved on container 2 by the person who had rejected it | Completed |
| Two decisions for the same approval at the same moment, one on each container, 20 times | One counts and the other gets 409, every time. An approved step ran once |
| The same `Idempotency-Key` on both containers at once, 20 times | 20 runs, not 40 |
| A schedule for every minute, seen by two workers | One run for each minute, none missing |

## Kafka

With `--kafka`, the workers also get their tasks as events.

| Check | Result |
|---|---|
| Events written to the outbox | 3,009, all sent, none set aside |
| Messages in the topic | 3,009 different events, none twice. Kafka may deliver an event twice, so this is a result and not a promise |
| Consumer group | Both worker containers have partitions, nothing left to read |
| "Task ready" events | 729, each handled once |

## One API container goes away

Four starts and four reads a second through nginx, with Kafka on:

| Step | Starts: tries, failed | Reads: tries, failed |
|---|---|---|
| Both API containers run | 47, 0 | 48, 0 |
| `api-1` is killed (`SIGKILL`) | 51, 1 | 50, 0 |
| `api-1` starts again | 93, 0 | 93, 0 |
| `api-2` is stopped (`SIGTERM`) | 51, 1 | 50, 0 |
| `api-2` starts again | 93, 0 | 93, 0 |

334 runs were accepted, stored once and completed. No task started twice. The slowest start took 0.8 s, with its repeat.

- **The first version of the setup was worse.** In one run 7 of 49 reads failed in the seconds after a container was killed. nginx waited 2 s for the dead container, and when it read the address list again during that wait, it
  gave up instead of asking the other container. It now waits 0.3 s. Of three runs since then, two had no failed request. This one had two failed starts (504): for these nginx still gave up instead of asking the other container, and the client's repeat worked.
- **A request can still fail.** nginx does not repeat a `POST` that it has already sent, because the container may have done the work. The client must repeat it with the same key, and then gets one run.

## Why it works

- **Sessions and state are in PostgreSQL.** All nodes sign tokens with the same secret, and each request checks its session in the database (ADR-052).
- **Decisions lock the run** in PostgreSQL, so two nodes decide one after the other, and the second one sees the first.
- **Workers never talk to the API.** They share only the queue in PostgreSQL and the events in Kafka.
- **A start is unique by a database constraint** on workspace and key, not by a check in one process.

What is **not** shared: the limits on sign-ins and on requests per minute are counted by each node, so two API containers allow up to twice as many ([known limitations](known-limitations.md)).

## Not tested

Several machines, their networks and clocks, a second nginx, failover of PostgreSQL or Kafka, or more load than one container could take. These numbers do not show that two containers are faster than one.

## Run it again

```bash
docker build -t orchestrix-app .
node scripts/multi-instance-test.mjs --image orchestrix-app --kafka      # without --kafka: PostgreSQL only
```
