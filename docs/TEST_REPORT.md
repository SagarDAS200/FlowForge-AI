# FlowForge AI verification report

**Date:** 2026-12-27
**Result:** Runnable development implementation verified on local native services in a Linux execution workspace. Not a production certification.

## Executed test results

| Test suite / check | Result | Scope |
|---|---|---|
| Native PostgreSQL migration SQL | PASS | PostgreSQL 15.15 executed the migration; 16 application tables created |
| Final Java core integration suite | 12 passed, 0 failures, 0 errors | Spring Boot 3.5.0, real PostgreSQL 15.15, Flyway V1 |
| Final real RabbitMQ suite | 2 passed, 0 failures, 0 errors | Real RabbitMQ 4.0.5 and PostgreSQL 15.15 |
| Python advisor suite | 6 passed, 0 failures | Rule analysis, malformed count, robust anomalies, workflow draft, unsupported instruction, Isolation Forest + MAD |
| Java build/package | PASS | Executable Spring Boot JAR built and started |
| Browser end-to-end | PASS | Chromium 156 headless; logged in with local API key, submitted real retry demo, verified two attempts and completion, called FastAPI analysis, created and completed a four-step DAG, checked 390px viewport and no JS page exceptions |
| PostgreSQL persistence | PASS | Native PostgreSQL process stopped then restarted using same data directory; completed job and successful Flyway history persisted |
| JS syntax | PASS | Node syntax check of dashboard script |

20 automated Java/Python test methods passed (12 + 2 + 6); browser and restart checks are separate. The browser screenshot, captured from the actual running application with test data, is in this folder.

## Java core suite coverage

1. Clean Flyway migration, exact table/enum counts and seed types, re-migrate without new changes.
2. Job submission idempotency and mismatched payload rejection.
3. Concurrent outbox claim, expired claim and stale confirm rejection.
4. Concurrent worker claims, expired lease recovery, stale token rejection.
5. Retry scheduling, generation rejection, attempt exhaustion and dead-letter event.
6. Outbox expiry at attempt limit and idempotent manual recovery.
7. Cancellation fences a running worker.
8. DAG dependency ordering and cycle rejection.
9. Missing API key rejected and another tenant cannot read a job.
10. Invalid attempt/lease/workflow tuples rejected by database checks.
11. Cross-workflow and cross-team composite foreign key rejection, exact step-job tuple and referenced workflow deletion restriction.
12. Worker deletion with active and historical references rejected; invalid outbox claim state rejected.

## Live-broker checks

- Actual publish → worker receive → transient failure → database-scheduled retry → second attempt success, then duplicate old generation delivered without increasing attempt count.
- Mandatory unroutable publish received a confirm ACK **and** a return. The publisher logic checks both. The actual broker test verifies the correlation return facility; a separate end-to-end test for the publisher's state transition on a deliberately unbound dispatch queue remains recommended.

## Evidence

Final logs returned:

```text
CoreIntegrationTests: Tests run: 12, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
BrokerIntegrationTests: Tests run: 2, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
Python advisor: Ran 6 tests ... OK
Spring Boot repackage: BUILD SUCCESS
API healthy
PASS: authenticated dashboard, retry job with 2 attempts, AI analysis, DAG execution, responsive layout, no JS page exceptions
PASS: completed job and Flyway V1 history survived native PostgreSQL stop/start
```

Build: Maven 3.9.11, Java runtime 21.0.13.1. The execution workspace's stripped Java runtime exposes the compiler but lacks the standard --release support files. Local verification therefore used `-Dmaven.compiler.release= -Dmaven.compiler.source=21 -Dmaven.compiler.target=21`; a normal full JDK 21 can use the provided POM without this override. The final UI static-asset fix was repackaged and re-tested end-to-end after the Java suites.

Python verification used the workspace's available FastAPI 0.141.1, Pydantic 2.13.4, httpx 0.28.1, and scikit-learn 1.8.0. The requirements pin compatible earlier versions for reproducibility; those exact pinned combinations have not been installed/tested in this environment. The CI job is provided for that verification.

The initial browser attempt exposed mobile horizontal overflow, which was fixed and re-tested. Earlier Java compilation and Mockito-agent environment issues were corrected; final suite passed. The mandatory-return test emitted a Spring AMQP warning that no generic return callback was registered; the correlation-specific returned message was present, as asserted. Mockito emitted a self-attach warning; the included subclass mock-maker configuration allowed the test suite to pass.

## Not executed / remaining acceptance work

- Docker Desktop and its exact PostgreSQL 15-alpine / RabbitMQ **3.13-management-alpine** Compose images were unavailable in the execution workspace. Native runtime testing used PostgreSQL 15.15 and RabbitMQ 4.0.5. CI is configured for the specified Compose-compatible broker image, but has not run remotely.
- Windows PowerShell startup script, Docker named-volume container restart, measured 4 GB system memory, Prometheus/Grafana profile and host-network scraping were not executed. Native PostgreSQL restart is evidence for local data persistence, not a Docker volume test.
- Full broker network outage, confirm timeout + late real broker callback, process kill during a remote side effect, multiple app replicas under load, queue durability after broker crash, prolonged recovery backlog, legacy schema baseline, and migration V2 upgrade still require additional integration/fault testing.
- Optional real LLM provider requests were not executed; no API credentials were used. Rules and ML demonstration endpoints were exercised locally. No real-world model accuracy or reliability claims.
- No security audit, vulnerability scan, performance benchmark or real production deployment was performed.
- External side-effect handlers, Redis, React/WebSocket frontend, full user authentication and production deployment are deliberately not implemented; see Architecture Decisions.

## Run the verification yourself

Core: `mvn -B -Dtest=CoreIntegrationTests test` (uses Testcontainers or explicitly configured disposable DB). Broker: set FLOWFORGE_BROKER_TESTS=true and a disposable flowforge_test DB; run `mvn -B -Dtest=BrokerIntegrationTests test` against a dedicated local broker. AI: `python -m unittest -v test_main.py` inside ai/. Do not run destructive tests on an existing user database or shared broker.

Optional browser repeat: from repository root install Playwright in a disposable development environment (`npm install --no-save playwright`, `npx playwright install chromium`). Start a fresh test workspace with AI_URL configured, export its API key, and run `node ops/ui-smoke.cjs`. The script creates real demo data, expects a new workspace, and may need an increased timeout on a slow Windows machine.
