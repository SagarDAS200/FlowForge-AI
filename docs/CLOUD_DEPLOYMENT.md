# Cloud demo staging — release candidate

**Status:** native Java/PostgreSQL/RabbitMQ/Python and Chromium checks passed.
The new container/edge workflow still needs to pass on GitHub Actions.
**Not approved for internet exposure yet.** See the release gates below.

![FlowForge shared synthetic public demo (native staging test)](cloud-demo.png)

## 1. Design and security boundary

This is a **separate synthetic demo**, not a public administrator workspace.
The original native Windows startup, stored data, Flyway V1 migration,
API key file, and Docker Compose local development configuration are unchanged.

- Default profile: existing private API-key read/write access; public demo disabled.
- Cloud profile: no bootstrap administrator API key; a fixed **public marker**
  is accepted only for read access to the reserved demo tenant and the four
  predefined demo actions. The marker is not a secret or an authentication system.
- Presets use the real asynchronous execution code: transform, retry, permanently
  failing job, four-step branching DAG. Inputs are fixed on the server.
- Public arbitrary submissions, workflow creation/starts, job cancellation and
  dispatch recovery are rejected by the API, not merely hidden in the UI.
- The shared demo is seeded once. Recent matching actions reuse the previous run
  for five minutes. At most 40 actions per rolling 24 hours and 500 per database
  lifetime by default (including the four initial examples). A PostgreSQL team
  row lock serializes the quota check and audit record. Existing results remain
  readable if the budget is exhausted. Do not delete audit records to bypass
  limits; plan a controlled retention/reset mechanism before ongoing use.
- Cloud API: 256 KiB body cap, 40 API requests per client and 240 globally per
  fixed ten-second window, with bounded memory. This is a single-instance
  safeguard, not distributed denial-of-service protection. Caddy replaces the
  client-IP header; do not expose the Java port or trust arbitrary forwarded headers.
- The edge permits only the static dashboard and API paths. Database,
  broker, advisor and Actuator endpoints have no published host port. Caddy
  applies CSP/framing/referrer/content-type headers and supports automatic
  HTTPS with a real DNS name in a later deployment step.
- PostgreSQL uses a separate, non-superuser application owner. Initialization
  creates only the login and database; existing Flyway V1 creates the schema.
  The PostgreSQL administrator, app and RabbitMQ passwords are generated
  separately. No local credentials, real data, or external LLM key is reused.
- Advisor runs rules only. No paid model, arbitrary code execution or arbitrary
  external HTTP job handler is provided in public mode.
- Container memory ceilings are estimates, not a measured production capacity.
  No public storage, autoscaling, enterprise authentication, RBAC UI, external
  secrets manager, high availability, backups, or per-visitor private accounts
  are implemented.

## 2. GitHub staging (recommended first; no Docker required on Windows)

From the existing repository, create a separate branch, overlay the upgrade
files, stage only the paths in `ops/cloud-upgrade-files.txt`, and push the branch.
Do not commit the existing local key, credential files, installers, or JAR.
Do not stage unrelated local changes to `docs/TEST_REPORT.md`.

In GitHub Actions, verify both **FlowForge CI** and **Cloud demo smoke** on the
staging branch. The latter generates disposable credentials, builds the separate
stack, tests the reverse proxy and actual jobs, inserts a deliberately fake
private tenant to test isolation, checks quota and restart behavior, and removes
the temporary volumes. It does not deploy to the internet.

## 3. Optional local staging on a Linux Docker host

This is **not** the existing Windows native launcher. Do not run it on the
Windows laptop unless Docker is installed and sufficient RAM is available.
A Linux VM with around 4 GB RAM is a reasonable starting target to measure;
actual memory use and hosting cost need verification.

```bash
python3 ops/generate_cloud_env.py
docker compose --env-file .env.cloud -f compose.cloud.yml up -d --build --wait
python3 ops/cloud_smoke.py
```

Open http://localhost:18080 on the staging host. When using a remote Linux VM,
use an SSH local port forward to reach staging without opening it to the public.
Click **Try the demo**; no private API key is required.

The secret file is ignored by Git and the generator refuses to overwrite it.
Never paste its contents into issues, screenshots or chat. Keep it private.

Stop without deleting data:

```bash
docker compose --env-file .env.cloud -f compose.cloud.yml down
```

Removing volumes with `down -v` destroys this synthetic staging database and
broker history. Only use it on disposable CI/staging environments with approval.

## 4. Mandatory release gates before making the app public

1. **Upgrade the unsupported framework.** The current baseline uses Spring Boot
   3.5.0. The Spring team announced the last 3.5.x open-source release in June
   2026 and recommends 4.0.x or 4.1.x for ongoing OSS support:
   https://spring.io/blog/2026/06/25/spring-boot-3-5-16-available-now/
   Upgrade to a currently supported release, verify the dependency changes,
   re-run the core, broker, advisor, browser and cloud tests.
2. Scan Maven and Python dependencies and the built runtime images; patch
   actionable vulnerabilities. Dependabot is configured to assist with tracking
   updates; it is not itself a passing vulnerability scan. Pin deployed images
   to verified digests and establish rebuild/patch cadence.
3. Verify the new Actions workflow and reverse proxy behavior in the actual
   target environment. Test that only the intended ports are reachable and
   that forwarded-header spoofing cannot increase the request limit.
4. Choose a provider and confirm the cost and quota. Use a dedicated VM/stack,
   a DNS name, HTTPS, host firewall, restricted SSH access, cloud budget
   alerting and a backup/retention plan. No billing or domain changes have been
   made. The current compose publishes the edge to **127.0.0.1 only on purpose**.
   An explicit reviewed production overlay is needed to bind public 80/443.
5. Confirm actual HTTPS certificate validity, private infrastructure, functional
   smoke, error/abuse monitoring, and clean repository history before sharing
   the live demo link. Never publish your existing local API key.

## 5. Native verification performed 2026-12-29

The revised Java sources were compiled using Java 21 and the runtime libraries
from the previous packaged JAR (Spring Boot 3.5.0). This is not a fresh Maven
build of the new dependency graph. No Docker daemon is available in the review
environment. The tests used an isolated PostgreSQL 15.15 cluster with SCRAM
authentication and a non-superuser app owner, RabbitMQ 4.0.5, the Python
advisor, real HTTP requests, and headless Chromium. No user database or local
Windows service was modified.

Passed:
- Flyway V1 on a clean DB; seed actual work using the queue and worker.
- Invalid/missing marker; reject arbitrary mutation and invalid preset.
- Oversized fixed-length and chunked request bodies; shared recent-run reuse under concurrent requests.
- Correct uppercase result, retry on second attempt, dead-letter on attempt
  exhaustion, four-step DAG and advisor result; inspect outbox.
- Cancel/recover/ordinary workflow starts rejected; nonexistent job hidden.
- A real second tenant was inserted with a fake private API key; its existing job and key were inaccessible in cloud mode.
- Per-client API rate limit and window expiry; persisted run quota and restart.
- Cloud startup refuses a configured administrator API key.
- Local profile remains API-key protected and public demo is disabled.
- Chromium desktop/mobile layout, real retry/advisor/workflow UI and hidden
  private controls; no JavaScript exceptions in the test.
- YAML parsing, Python syntax, JavaScript syntax, and independent credential
  generation with no-overwrite protection.

Not yet verified here: Docker image builds, Caddy end-to-end, exact
RabbitMQ 4.4 image behavior, GitHub CI for the revised commit, supported
Spring upgrade, dependency/image vulnerability scan, hosting, DNS and TLS.
