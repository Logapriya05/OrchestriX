# P3-19: final security assessment of libraries, Java and container images

| | |
|---|---|
| Date | 30 December 2026 |
| Code assessed | `main` at `d70bb855578b049de77a92257e25d87fadba8d44` |
| Scanned and run on 29 December 2026 | `4d7af2184e679bdb7f0da25f08f3c547973cea4c`. The runtime dependencies, images and settings of `d70bb85` are the same |
| Last deployment seen for the hosted demo | `4d7af21`, 29 December 2026 |
| Release tag | `v0.1.0` = `87437c7237684d86f445a29de2ec4db761857fd5`, unchanged |
| Status | Findings documented. Most risks remain open and are not accepted (section F) |

**Update, 30 December 2026:** after this assessment, the application moved to Spring Boot 4.2.1 and the optional broker to Kafka 4.4.0 (ADR-050). A new scan of the application gives 0 reports.
The text below describes the versions before that ([current state](../known-limitations.md#dependencies-and-known-vulnerabilities)).

This is a review of known vulnerabilities in third-party parts of OrchestriX. It is not a complete security audit, not a penetration test
and not proof that the application is secure.

**Update, 30 December 2026, after this assessment.** [PR 41](https://github.com/Logapriya05/OrchestriX/pull/41) (`d12f2512`) added a workaround for CVE-2026-59413 to the application, and the hosted demo deployed that commit successfully.
At that time the library was not fixed: Spring Boot was still 3.5.16. The statements about this CVE below were updated, with details in [section B](#spring-advisories-that-the-scanner-misses).
Everything else still describes `d70bb85` and the deployment `4d7af21`. The Java version of the new deployment was not checked.

## A. Executive summary

**Outcome.** No finding was shown to be exploitable in this application, but no exploit was attempted either. The vulnerable library versions are still in the application.
One flaw was confirmed to be reachable without signing in: CVE-2026-59413 in Spring Boot. In the few requests that were tried, it exposed no component details. Since PR 41 the application refuses the tested requests. The affected library remains.

**Scope.** The Java libraries of the application, its Java base image, the Java runtime, the frontend packages, and the optional images in `docker-compose.yml`.

| | What |
|---|---|
| Fixed | The Java runtime in the built image, the hosted demo and the owner's Temurin installation has the fix for CVE-2026-114938. Earlier library updates cut the application reports from 47 to 24 ([PR 28](https://github.com/Logapriya05/OrchestriX/pull/28)). All Compose ports are limited to `127.0.0.1` ([PR 35](https://github.com/Logapriya05/OrchestriX/pull/35)) |
| Documented, not fixed | The other 24 application reports, 24 Spring advisories that the scanner misses (one of them, CVE-2026-59413, has a workaround), CVE-2026-59378, 240 base image reports |
| Verified | Scan counts, Java versions, which classes and system libraries Java loaded in two local runs, the behaviour of CVE-2026-59413 for three values, and later the workaround for the requests listed in section B |
| Deferred | Updates of Snappy, LZ4 and Log4j, any change of the base image, and Spring Boot 4 |

**Does a confirmed exploitable vulnerability remain?** None was demonstrated. That is not the same as "none exists":

- CVE-2026-59413 is still present in the library. A workaround refuses the tested requests, but not every possible request was tried.
- With Kafka switched on, several more advisories may become reachable. Kafka is off by default and in the hosted demo.
- Spring Boot 3.5 has had no free security fixes since 30 June 2026.

**Main limits.** Reachability was judged mostly by reading code and advisories. The images of the Compose services were scanned but their reports were not assessed. The scanner misses some advisories,
so the lists may be incomplete. [Section G](#what-was-not-tested) lists what was not tested.

### Labels

| Label | Meaning |
|---|---|
| CONFIRMED REACHABLE | The affected behaviour was seen in a local run |
| CONDITIONAL | Possible only if the named conditions are met. Not reproduced |
| THEORETICAL | The affected code is called, but no way to give it harmful input was found |
| NOT REACHED | A classification from source review: no use of the affected feature was found. It is not proof that the vulnerability cannot be exploited |
| UNVERIFIED | Not checked, or not confirmed by an official source |

### How the evidence was obtained

| Kind | What was done |
|---|---|
| Source review | Application code, configuration, library code and advisories were read |
| Local run | The image was built from the `Dockerfile` and run with Kafka off and with Kafka on. For the build, only the build stages were adapted to the network of the test machine |
| Integration tests | The normal test suite, including tests with a real PostgreSQL and a real Kafka broker. It tests correct behaviour. It does not test any advisory |
| Live host | Health and the list of deployments. No security request was sent to the hosted demo during the assessment. The requests listed in section B were sent after PR 41 |

## B. Application libraries

Trivy 0.77.0 gives **24 reports for 22 advisories**: 7 critical, 6 high, 10 medium and 1 low. A repeated scan of the same libraries on 30 December 2026, with the scanner database of 29 December, gave the same 24.
None of the 24 is CONFIRMED REACHABLE.

| Result | Reports |
|---|---|
| CONFIRMED REACHABLE | 0 |
| UNVERIFIED for the Kafka client (accepted residual risk) | 2 |
| CONDITIONAL | 2 |
| THEORETICAL | 2 |
| NOT REACHED | 18 |
| **Total** | **24** |

### All 24 reports

The severity is the one the scanner shows. The maintainers sometimes rate the same advisory differently.

| # | Library | Advisory | Severity | About | Result |
|---|---|---|---|---|---|
| 1 | spring-webmvc 6.2.19 | CVE-2026-47884 | Critical | XSLT views | NOT REACHED |
| 2 | spring-webmvc 6.2.19 | CVE-2026-47890 | Critical | Server-sent events with view fragments | NOT REACHED |
| 3 | spring-webmvc 6.2.19 | CVE-2026-59313 | Critical | Server-sent events in functional routes | NOT REACHED |
| 4 | spring-boot-autoconfigure 3.5.16 | CVE-2026-59414 | Critical | Trailing slash and `EndpointRequest` or `PathRequest` rules | NOT REACHED |
| 5 | spring-boot-actuator-autoconfigure 3.5.16 | CVE-2026-59414 | Critical | Same advisory, second library | NOT REACHED |
| 6 | spring-beans 6.2.19 | CVE-2026-59282 | High | Unlimited list growth in data binding | NOT REACHED |
| 7 | spring-web 6.2.19 | CVE-2026-47889 | High | WebFlux cookies on Jetty 12 | NOT REACHED |
| 8 | spring-web 6.2.19 | CVE-2026-59281 | Medium | Field errors rendered as HTML | NOT REACHED |
| 9 | spring-security-web 6.5.11 | CVE-2026-59273 | Medium | `ELRequestMatcher` | NOT REACHED |
| 10 | spring-security-core 6.5.11 | CVE-2026-59276 | Medium | Comparisons that are not constant-time | NOT REACHED |
| 11 | spring-security-web 6.5.11 | CVE-2026-59276 | Medium | Same advisory, second library | NOT REACHED |
| 12 | kafka-clients 3.9.2 | CVE-2026-111108 | Critical | Memory exhaustion of the **broker** | UNVERIFIED for the client |
| 13 | kafka-clients 3.9.2 | CVE-2026-111115 | Critical | Memory exhaustion of the **broker** | UNVERIFIED for the client |
| 14 | snappy-java 1.1.10.5 | CVE-2026-108106 | High | Up to 2 GB of memory for a small input | CONDITIONAL |
| 15 | snappy-java 1.1.10.5 | CVE-2026-93451 | High | Buffer overflow | NOT REACHED |
| 16 | snappy-java 1.1.10.5 | CVE-2026-93452 | High | Buffer overflow | NOT REACHED |
| 17 | snappy-java 1.1.10.5 | CVE-2026-116590 | Medium | Access outside an array | THEORETICAL |
| 18 | lz4-java 1.10.1 | CVE-2026-106451 | High | Insecure temporary file | CONDITIONAL |
| 19 | lz4-java 1.10.1 | CVE-2026-59949 | Medium | Missing checks in the checksum code | THEORETICAL |
| 20 | lz4-java 1.10.1 | CVE-2026-106450 | Medium | Too much memory | NOT REACHED |
| 21 | lz4-java 1.10.1 | CVE-2026-106452 | Medium | Too much memory | NOT REACHED |
| 22 | lz4-java 1.10.1 | CVE-2026-106453 | Medium | Untrusted length value | NOT REACHED |
| 23 | lz4-java 1.10.1 | CVE-2026-106449 | Low | Stack exhaustion from empty blocks | NOT REACHED |
| 24 | log4j-api 2.24.3 | CVE-2026-49844 | Medium | Invalid JSON from `MapMessage` | NOT REACHED |

### Spring and Spring Security (1 to 11)

- **1 to 3:** no XSLT view, no route that streams server-sent events and no functional route was found.
- **4 and 5:** `SecurityConfig` uses neither `EndpointRequest` nor `PathRequest`. It lists the public paths and requires sign-in for everything else. In a local run, `/actuator/env/` and `/api/v1/workflows/`
  without a token answered 401.
- **6 to 9:** no form binding of user-chosen property paths, no WebFlux or Jetty, no HTML rendering of errors and no `ELRequestMatcher` was found. The API reads JSON bodies.
- **10 and 11:** the [official list](https://spring.io/security/cve-2026-59276) names five affected parts. The application configures none of them. It checks signed JWTs and uses `BCryptPasswordEncoder`.
  An earlier review said that this could not be ruled out. That was corrected, not fixed.

### Kafka: broker and client are different findings

[Kafka's own list](https://kafka.apache.org/community/cve-list/) describes CVE-2026-111108 and CVE-2026-111115 as attacks on the **broker**.

- **Broker: CONDITIONAL.** The optional Compose broker is Kafka 3.9.2, an affected version. Someone who can connect to it may be able to exhaust its memory. The application does not contain this broker.
- **Client library: accepted residual risk, not proven safe.** The scanner reports `kafka-clients`, which contains the same message classes. No attack on a client is described there, and none was shown here.
  A risk for the client was not tested separately and is not ruled out. The classes were loaded only with Kafka on.

### Snappy, LZ4 and Log4j (14 to 24)

- **Snappy, 14:** the Kafka client unpacks Snappy messages with `SnappyInputStream`. This needs Kafka on and someone who can write to the topic.
- **LZ4, 18:** needs Kafka on, LZ4 in use, and a hostile user on the same machine who shares the folder for temporary files.
- **17 and 19:** Kafka calls the affected methods, but sets the ranges itself.
- **15, 16 and 20 to 23:** the Kafka client does not use the affected methods or classes.
- **24:** no use of `MapMessage` was found.
- No compression class was loaded in the local run with Kafka on. That does not protect the application, because whoever writes a message chooses its compression.

### Spring advisories that the scanner misses

At least 24 more advisories cover the versions used here. All 24 were read on Spring's own site, spring.io. They are **not** part of the 24 reports above,
and they are a different group from the 19 numbers from third-party pages in [F5](#f5-other-unverified-items).

| Result | Advisories |
|---|---|
| CONFIRMED REACHABLE (1) | Spring Boot: CVE-2026-59413, before the workaround in PR 41 |
| CONDITIONAL (4) | Spring Kafka 3.3.16: CVE-2026-59278, -59401, -59406, -59432 |
| NOT REACHED (19) | Spring Boot: CVE-2026-59372, -59409, -59411. Spring Framework: CVE-2026-59283, -59314, -59374, -59389, -59398, -59429, -59430, -59431, -59451, -123889, -123896, -123897. Spring Security: CVE-2026-59329. Spring Data JPA: CVE-2026-47834. Spring Kafka: CVE-2026-59317, -59399 |

**CVE-2026-59378: one more official advisory, NOT REACHED.** This number was first known only from a third-party page. [Spring's own page](https://spring.io/security/cve-2026-59378) (high) was read on 30 December 2026, as a stored copy of 29 December.
It confirms the advisory, and that Spring Boot 3.5.0 to 3.5.17 is affected. The flaw needs an application built with Jersey. Jersey is not in the dependency tree and not among the 136 Java packages in the image. The application uses Spring MVC.
It is not one of the 24 above.

**[CVE-2026-59413](https://spring.io/security/cve-2026-59413) (medium).** A query parameter can replace a part of an actuator path that a security rule relies on.

- Observed before the workaround, local run, no token, public address `/actuator/health/liveness`: `path=readiness` returned HTTP 200 with status UP. `path=db` and `path=diskSpace` returned 404. No component details were exposed in these requests.
- Inferred from the source code of Spring Boot 3.5.16: the 200 response came from the readiness group, which is public anyway, and the 404 responses come from `show-details: never`.
- **Workaround in the application**, merged as `d12f2512` ([PR 41](https://github.com/Logapriya05/OrchestriX/pull/41)): `SecurityConfig` refuses every request under `/actuator/health` that has a `path` parameter. `HealthPathOverrideIT` tests this with component details switched on and a group that is not public.
- Observed on the hosted demo after it deployed `d12f2512`, 30 December 2026:

  | Request | Without a token | With a token |
  |---|---|---|
  | `/actuator/health`, `/actuator/health/liveness`, `/actuator/health/readiness` | 200, status UP | 200 |
  | `/actuator/health/liveness?t=1` (another parameter) | 200, status UP | 200 |
  | Nine health requests with a `path` parameter, one with an encoded name | 401 | 403 |
  | `/actuator/health/db`, `/actuator/health/diskSpace` | 401 | 404 |

  The public answers contained the overall status and the names of the two public groups, but no component details.
- Not tested: other requests on the hosted demo. The Render dashboard and logs were not inspected. These results do not prove that the application is safe for production.
- **The library itself is not fixed.** Spring Boot remains at 3.5.16 and has not been upgraded. The free fixes are only in Spring Boot 4.0.10 and 4.1.3. The rule covers the health endpoint only and can be removed after such an upgrade.

**Spring Kafka.** The four advisories need Kafka on and someone who can write to the topic. A harmful message header can then make the consumer run out of memory, stop again after every restart, look up a host name
or load a class. `TaskEventConsumer` uses the affected default header mapper. Nothing was reproduced.

**Frontend.** Trivy and `npm audit` found nothing in 93 packages.

## C. Base image and Java runtime

### Packages of the image

The image is built from `eclipse-temurin:21-jre`, digest `sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b`. The tag had this digest on 28, 29 and 30 December 2026.
The scan gives **240 reports**: 11 high, 217 medium, 12 low, none critical. One advisory is counted once for every installed package it is in.

| Group | Result | High | Medium and low | Advisories (medium and low) |
|---|---|---|---|---|
| Installed, no use by the running application found | NOT REACHED | 5 | 169 | 84 |
| In the C library (glibc), which Java loads. The conditions below were not observed | CONDITIONAL | 0 | 40 | 10 |
| Need an attacker who already runs code in the container | CONDITIONAL | 6 | 20 | 4 |
| **Total** | 174 NOT REACHED, 66 CONDITIONAL | **11** | **229** | **98** |

**Why the 40 glibc reports are CONDITIONAL.** They are 10 advisories, each counted for 4 packages. Java loaded glibc in both local runs, so the affected library is in use.
The conditions that the advisories name were not observed:

| Advisories | Condition | What was found |
|---|---|---|
| CVE-2026-100290, -145112, -126765, -115819, -146837 | The program calls certain functions for regular expressions, file patterns, wide-character input or message catalogs | No library of the Java runtime imports these functions |
| CVE-2026-121757, -121758, -124024 | The program converts text from or to certain rare character sets, and the attacker controls the input and the character set | Three libraries of the Java runtime import the conversion function `iconv` (debugger, instrumentation, splash screen). None was loaded in the two runs |
| CVE-2026-146838 | The program uses the rare character set CP1255 or CP1258 and a buffer that is too small for it | The two functions named in the advisory are not imported. The JVM imports a related one, `wcstombs`. The image sets UTF-8 |
| CVE-2026-148716 | The DNS option `no-aaaa` is set and a DNS server sends a crafted answer | Java uses DNS. The option was not set in the local container. The setting at Render was not checked |

**Limit:** two runs and a look at the imported functions do not show that no exploitable path exists. Calls inside glibc, native code in the application's own libraries and other settings were not examined.

- **High:** 5 are in `pebble`, a program that the start command never runs (CVE-2026-97044, -97048, -97049, -97050, -97053). 6 are two advisories for local attackers: CVE-2026-136270 in 4 glibc packages
  and CVE-2026-150246 in 2 `shadow` packages. CVE-2026-136270 is counted in the last group, not with the other glibc reports, because it needs someone who can start privileged programs in the container.
- **Fixes:** a fixed version is listed for all 11 high reports and for 152 of the 229 others. For 77 there is none.
- **Loaded and unused libraries:** in two local runs, with Kafka off and on, Java loaded only glibc from the packages of the image. Not loaded in a test does not mean safe. The runs did not cover every path.
- **The local attacker:** the last group assumes that someone already runs code in the container. The application runs there as a normal user, not as root. A different flaw that gives such access would make these reports matter.
- Nothing in the image was changed. The image is not free of vulnerabilities.

### Java runtime: CVE-2026-114938

This is a memory error in Java's Base64 decoder. According to [Eclipse Temurin](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell), it may let an attacker without an account run code on x64 processors with AVX-512 VBMI.
The fix for Java 21 is 21.0.13.1. Trivy does not report it for this image.

| Environment | Java | State | Evidence |
|---|---|---|---|
| Image built in CI from `d70bb85` | 21.0.13.1 | Fixed version, verified | CI log |
| Image built locally from `4d7af21` | 21.0.13.1 | Fixed version, verified | Local run |
| Hosted demo, `4d7af21` | 21.0.13.1 | Fixed version, verified by the owner | Startup log of 29 December 2026 |
| Owner's laptop, Temurin | 21.0.13.1+2-LTS, before 21.0.12+8 | Fixed version, verified | `java -version` on 30 December 2026. Official installer, checksum and signature checked |
| CI test machines | 21.0.13+2 | **Reported affected** | CI log. They handle only test data of this project |
| Maven build stage | 21.0.12.1 | **Reported affected** | Not part of the final image |
| Optional Compose Kafka image | 21.0.10 | **Reported affected** | Local development only |

A second Java installation on the owner's laptop was not assessed.

Which of these machines have an affected processor was not checked.

## D. Optional Compose images

These images are for local development. The hosted demo does not use Compose. They were scanned on 29 December 2026. **Their reports were counted, not assessed, and none of the services was penetration-tested.**

| Image | Reports | Critical | Starts with a plain `docker compose up` | Published port (127.0.0.1) | Does the service ask for a sign-in? | Credentials set by Compose |
|---|---|---|---|---|---|---|
| `postgres:16-alpine` | 79 | 1 | **Yes** | 5432 | Yes, a password | User name `orchestrix` by default. The password has no default: Compose stops until it is set |
| `apache/kafka:3.9.2` | 284 | 11 | No, profile `kafka` | 9092 | **No** | None |
| `prom/prometheus:v3.5.0` | 271 | 5 | No, profile `observability` | 9090 | **No** | None |
| `grafana/grafana:12.1.1` | 592 | 15 | No, profile `observability` | 3000 | **No**. Anonymous access is switched on, with the read-only role `Viewer` | None. The admin account is not created, and the sign-in form and basic sign-in are switched off |
| `jaegertracing/all-in-one:1.76.0` | 259 | 5 | No, profile `observability` | 4318, 16686 | **No** | None |

- A port on `127.0.0.1` is not published to other computers. It is not a sign-in and gives no protection against programs on the same computer. Every one of them can still connect.
- Whoever can connect to the Kafka broker can write to its topics. No rules limit this.
- The application uses the superuser account of PostgreSQL.
- **This table describes `d70bb85`.** Only the older release `v0.1.0` has default passwords for PostgreSQL and the Grafana admin, and publishes these ports on all network interfaces. The tag was not changed.
- A database volume created with the old default keeps that password until it is changed.
- More limits: [known limitations](../known-limitations.md#the-compose-services-are-for-this-computer-only).

The two images used only to build the application were scanned too: `node:22-alpine` 66 reports (1 critical), `maven:3.9-eclipse-temurin-21` 595 (none critical). They are not part of the final image and were not assessed.

## E. Remediation and history

| Change | Merged (UTC) | Commit | Content |
|---|---|---|---|
| [PR 38](https://github.com/Logapriya05/OrchestriX/pull/38) | 30 Dec 2026, 04:11 | `42df7ba1f22dc098ca3d06f742324d307d69d1f8` | Documentation only: `README.md` and `docs/known-limitations.md` |
| [PR 39](https://github.com/Logapriya05/OrchestriX/pull/39) | 30 Dec 2026, 05:29 | `d70bb855578b049de77a92257e25d87fadba8d44` | Cleanup after two code reviews: 2 documents, 3 test files, 1 source comment |

**PR 38 corrected statements. It fixed no vulnerability.** PR 39 closed five review findings. None of them was a vulnerability:

| Finding | Was | Closed by | File |
|---|---|---|---|
| D-1 | ADR-048 was too certain about repeated requests of the AI client | Wording | `DECISIONS.md` |
| D-2 | ADR-048 did not mention one more case in which the client repeats a request | Wording | `DECISIONS.md` |
| D-3 | A test depended on the order of the tests | Test change | `AnthropicNoRetryIT.java` |
| L-1 | A test did not read the saved value back from the database | Test change | `EmojiAtTextLimitIT.java` |
| L-2 | A comment and a test name promised too much | Wording | `TextLimit.java`, `TextLimitTest.java` |

The sixth file is `DAILY_LOG.md`.

- **Neither PR changed a dependency, an image, a setting or executable production code.** The change in `TextLimit.java` is one comment.
- **CI on `d70bb85`:** backend, frontend, demo-image and crash-demo passed. Backend: 105 unit and 255 integration tests, no failures, none skipped.
- **Deployment:** both merge titles start with `[skip render]`. No new deployment appeared in GitHub's list after `4d7af21`. Render's own record was not checked, so a skipped deployment is **not confirmed**.
- **Release tag:** `v0.1.0` still points to `87437c7`.

## F. Remaining risks and deferred work

"Accepted" is used only where the owner accepted a risk explicitly. Documenting or deferring a finding does not fix or close it.
On 30 December 2026 the owner decided to leave all other risks open.

### F1. Findings from the review of PR 36 (AI budget)

They are not library vulnerabilities. They were outside the approved scope of PR 36 and PR 39. All were checked again in the code of `d70bb85`.

| Finding | What | Status |
|---|---|---|
| M-2 | After a server-side fallback, the recorded cost covers only the attempt that answered. The estimate can be too low | Open, deferred |
| L-2 | If one call costs more than what is left, the message says that the budget is used up, even if nothing was spent | Open, deferred |
| L-3 | If a request is interrupted and no database connection is free, its record can stay PENDING. The budget still counts it | Open, deferred |
| L-4 | Just after the time limit, a call that is finishing can be treated as old. The message is then wrong. The budget is not exceeded | Open, deferred |
| L-5 | Gaps in the tests of the AI budget. One of them, a lost connection followed by a different error, was closed in PR 36 | Partly open, deferred |

### F2. Deferred updates

| Item | Effect | Status |
|---|---|---|
| `snappy-java` 1.1.10.9, `lz4-java` 1.11.4, Log4j 2.25.5 | Would remove 11 of the 24 reports, according to the listed fixed versions. Not tried | Deferred |
| Spring Boot 4 | Needed for the other 13: 11 for Spring and 2 for the Kafka client | Deferred, separate project |
| Base image packages | Newer packages, Alpine or another Ubuntu version need compatibility tests | Deferred |

### F3. Second Java installation on the owner's laptop

**Unverified.** A second Java installation on the owner's laptop was not assessed. No statement is made that every Java installation on the laptop is safe.

### F4. Deployment record at Render

**Unverified.** The dashboard was not checked. Only the absence of a new deployment on GitHub was observed.

### F5. Other unverified items

| Item | Status |
|---|---|
| Reports of the Compose images and the two build images | Unverified, not assessed |
| 19 **other** Spring advisory numbers, found on pages of third parties and not assessed by the first review. They are not the 19 NOT REACHED advisories of section B, which were read on spring.io. Details below | Unverified |
| `zstd-jni` 1.5.6-4: contains zstd 1.5.6, a version affected by CVE-2026-124851. No official statement about `zstd-jni` was found | Unverified |
| 97 of the 98 medium and low advisories of the base image: read only in the scanner's database | Unverified against official sources |
| Processor type of each machine, image digest and DNS settings at Render | Unverified |

The first review recorded only the count of the 19 third-party numbers, not the numbers. On 30 December 2026 the pages of the same third party were read again, not completely.
They name these 15 numbers, which are neither in the 24 reports nor in the 24 advisories of section B. For none of them can it be proven that it was one of the original 19:

- Spring Boot: CVE-2026-59373, -59378, -59407, -59408
- Spring Framework: CVE-2026-59390, -59391, -59392, -59393, -59394, -59418, -59419
- Spring Security: CVE-2026-41707, -47841, -47842, -59270

These are two different questions:

- **Is the advisory official?** For CVE-2026-59378 yes, see [section B](#spring-advisories-that-the-scanner-misses). The other 14 were not checked on spring.io and stay UNVERIFIED.
- **Was the number one of the original 19?** Not known, not even for CVE-2026-59378. The group is therefore still counted as 19 and stays UNVERIFIED. At least 4 of its numbers are not identified.

### F6. Risks and who has decided on them

| Risk | Status |
|---|---|
| Kafka client library: CVE-2026-111108, CVE-2026-111115 | **Accepted residual risk**, owner, 28 December 2026 |
| CVE-2026-47884, -47890, -59313, -59414 | **Accepted as not applicable**, owner, 28 December 2026 |
| CVE-2026-59413 | Workaround applied with the owner's approval, 30 December 2026. The library is still affected, and this remaining risk is open. Not yet accepted |
| Spring Kafka (4), Snappy CVE-2026-108106, LZ4 CVE-2026-106451 | Open while Kafka can be switched on. Not yet accepted |
| LZ4 CVE-2026-59949, Snappy CVE-2026-116590 | Open, theoretical. Not yet accepted |
| The other NOT REACHED findings | Open: the versions are still affected. Not yet accepted |
| 240 reports of the base image | Open. Not yet accepted |
| Affected Java in CI, the Maven build stage and the Compose Kafka image | Open. Not yet accepted |
| Compose services without sign-in, and the affected broker | Open. Documented for local development. Not yet accepted |
| No free security fixes for Spring Boot 3.5 | Open. The upgrade is deferred. Not yet accepted |

## G. Final assessment and next steps

### Finding-status matrix

Three separate questions, one column each:

- **Technical result:** what the review found. NOT REACHED is a classification from source review. It is not proof that a vulnerability cannot be exploited.
- **Owner's decision:** "accepted" only where the owner said so explicitly. "Not yet accepted" means that the risk is open.
- **Remediation:** "deferred" means not done. A documented or deferred finding is not fixed.

| Finding | Count | Technical result | Owner's decision | Remediation |
|---|---|---|---|---|
| CVE-2026-59413 | 1 advisory | CONFIRMED REACHABLE before PR 41, no exposure seen in three requests. The tested requests are now refused | Remaining risk open, not yet accepted | **Workaround** in PR 41. Library fix deferred with Spring Boot 4 |
| Snappy CVE-2026-108106, LZ4 CVE-2026-106451 | 2 reports | CONDITIONAL | Open, not yet accepted | Deferred |
| Spring Kafka headers | 4 advisories | CONDITIONAL | Open, not yet accepted | Deferred with Spring Boot 4 |
| Kafka broker in Compose: CVE-2026-111108, CVE-2026-111115 | 2 advisories | CONDITIONAL | Open, not yet accepted | None planned |
| CVE-2026-114938 in CI, the Maven stage and the Compose Kafka image | 3 places | CONDITIONAL, reported affected | Open, not yet accepted | None planned |
| Snappy CVE-2026-116590, LZ4 CVE-2026-59949 | 2 reports | THEORETICAL | Open, not yet accepted | Deferred |
| CVE-2026-47884, -47890, -59313, -59414 | 5 reports | NOT REACHED | **Accepted as not applicable** | Deferred with Spring Boot 4 |
| Other Spring and Spring Security reports | 6 reports | NOT REACHED | Open, not yet accepted | Deferred with Spring Boot 4 |
| Other Snappy, LZ4 and Log4j reports | 7 reports | NOT REACHED | Open, not yet accepted | Deferred |
| Other Spring advisories missed by the scanner, read on spring.io | 19 advisories | NOT REACHED | Open, not yet accepted | Deferred with Spring Boot 4 |
| CVE-2026-59378, read on spring.io, not counted in the 19 above | 1 advisory | NOT REACHED | Open, not yet accepted | Deferred with Spring Boot 4 |
| Kafka client library: CVE-2026-111108, CVE-2026-111115 | 2 reports | UNVERIFIED for the client, not proven safe | **Accepted residual risk** | Deferred with Spring Boot 4 |
| Base image: no use found | 174 reports (5 high, 169 medium and low) | NOT REACHED | Open, not yet accepted | Deferred |
| Base image: glibc, loaded by Java, conditions not observed in two runs | 40 reports (medium) | CONDITIONAL | Open, not yet accepted | Deferred |
| Base image: needs an attacker who already runs code in the container | 26 reports (6 high, 20 medium and low) | CONDITIONAL | Open, not yet accepted | Deferred |
| Other Spring advisory numbers from third-party pages | 19 numbers | UNVERIFIED | Open, not yet accepted | Not decided |
| `zstd-jni` 1.5.6-4 | 1 library | UNVERIFIED | Open, not yet accepted | Not decided |
| Compose images | 1,485 reports | UNVERIFIED, not assessed | Open, not yet accepted | Not decided |
| Second Java installation on the owner's laptop | 1 installation | UNVERIFIED, not assessed | Open, not yet accepted | Not decided |
| Render's record of the skipped deployments | 2 merges | UNVERIFIED | Open | Not a vulnerability |
| M-2, L-2 to L-5 of PR 36 | 5 findings | Not vulnerabilities | Open | Deferred |
| CVE-2026-114938 in the built image, the demo and the laptop's Temurin | 3 places | Fixed version found | No decision needed | **Fixed** by newer Java versions |
| D-1 to D-3, L-1, L-2 | 5 findings | Not vulnerabilities | No decision needed | **Closed** by the changes in PR 39 |

### Remaining risk in short

With Kafka off, the most relevant points are the missing free fixes for Spring Boot 3.5 and CVE-2026-59413, which has a workaround but is still in the library. With Kafka on, the main risk is someone who can write to the topic.
Who can write is decided by the broker, and the Compose broker does not check it.

### Next steps

No dependency update is recommended now on the basis of this evidence. What makes sense:

1. The risks marked "Not yet accepted" in [F6](#f6-risks-and-who-has-decided-on-them) stay open. This document does not recommend accepting them all together.
2. Assess again **before** Kafka is used with a public or untrusted broker, before health details are switched on, before more actuator addresses become public, and when a new exploitable path is published.
3. Repeat the scan before a new release. Also read the advisories on spring.io and for the Java runtime, because the scanner misses some of them. Nothing repeated the scan automatically when this was written; the `Security scan` workflow does now.
4. When the base image or the Java version in CI is updated for another reason, check that Java is 21.0.13.1 or newer.
5. Plan Spring Boot 4 as its own project. Done after this assessment, see [ADR-050](../../DECISIONS.md).

### What was not tested

- No exploit was attempted. In this assessment, the only security probes were the limited local, unauthenticated checks for CVE-2026-59413 and CVE-2026-59414.
- The hosted demo was not tested for any advisory except CVE-2026-59413 after PR 41, with the requests listed in [section B](#spring-advisories-that-the-scanner-misses). Its image was not scanned.
- No harmful Kafka message or header was sent.
- The two local runs do not cover every path of the application.
- The real AI and email providers were not involved.
- Docker Desktop on Windows was not tested.
- Advisory pages were read through a tool that summarises them. Some copies were up to 5 days old.

## Evidence

Public: the repository at `d70bb85`, PRs [28](https://github.com/Logapriya05/OrchestriX/pull/28), [35](https://github.com/Logapriya05/OrchestriX/pull/35), [36](https://github.com/Logapriya05/OrchestriX/pull/36),
[38](https://github.com/Logapriya05/OrchestriX/pull/38), [39](https://github.com/Logapriya05/OrchestriX/pull/39) and, for the update, [41](https://github.com/Logapriya05/OrchestriX/pull/41) with their CI logs, the [known limitations](../known-limitations.md#dependencies-and-known-vulnerabilities),
the [threat model](../threat-model.md) and the linked advisories.

Kept by the owner outside this repository: the raw scan results, the list of all 240 base image reports, the dependency tree, the review reports of PR 36 and PR 37, the startup log of the hosted demo and the record of the Java update on the laptop.
