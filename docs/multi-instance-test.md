# Two API containers behind a load balancer

Two API containers, two worker containers and one PostgreSQL behind nginx, on **one machine**. The question was whether a node keeps something that another node needs, and what a user notices when one API
container goes away. This is not high availability: the machine, nginx and PostgreSQL are each a single point of failure.

Setup: [docker-compose.scale.yml](../docker-compose.scale.yml), [nginx.conf](../deploy/nginx.conf), decision ADR-054. Measured on 30 December 2026 with a 4 vCPU cloud container.

## Results

| Check | Result |
|---|---|
| A token from one container works on the other | 10 of 10 requests answered with 200 |
| After a sign-out, both containers refuse the token | 10 of 10 requests answered with 401 |
| The same `Idempotency-Key` sent twice at the same moment, 20 times | 20 runs, not 40 |
| Runs accepted while API containers were killed, stopped and started | 631 accepted, 631 stored once and completed, no task started twice |
| Both worker containers did part of the work | Yes |
| Slowest accepted start, with repeats by the client | 0.8 s |

The load was four starts and four reads a second for each step:

| Step | Starts: tries, failed | Reads: tries, failed |
|---|---|---|
| Both API containers run | 95, 0 | 96, 0 |
| `api-1` is killed (`SIGKILL`) | 97, 0 | 97, **8** |
| `api-1` starts again | 160, 0 | 160, 0 |
| `api-2` is stopped (`SIGTERM`) | 97, 0 | 97, 0 |
| `api-2` starts again | 161, 0 | 161, 0 |

- **Losing a container is not invisible.** 8 reads failed after the kill, in the seconds before nginx stopped using the dead container. The page asks again by itself, other clients must do that too.
- **Starts can fail in the same way.** In an earlier run of this test, 6 starts failed when `api-2` was stopped. nginx does not repeat a `POST` that it has already sent, because the container may have done the
  work. The client repeated them with the same key, and each gave one run.

## Why it works

- **Sessions and state are in PostgreSQL.** All nodes sign tokens with the same secret, and each request checks its session in the database (ADR-052).
- **Workers never talk to the API.** They share only the queue in PostgreSQL.
- **A start is unique by a database constraint** on workspace and key, not by a check in one process.

What is **not** shared: the limits on sign-ins and on requests per minute are counted by each node, so two API containers allow up to twice as many ([known limitations](known-limitations.md)).

## Not tested

Several machines, their networks and clocks, a second nginx, failover of PostgreSQL, or more load than one container could take. These numbers do not show that two containers are faster than one.

## Run it again

```bash
docker build -t orchestrix-app .
node scripts/multi-instance-test.mjs --image orchestrix-app --seconds 120
```
