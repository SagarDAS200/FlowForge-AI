# FlowForge AI

[![FlowForge CI](https://github.com/SagarDAS200/FlowForge-AI/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/SagarDAS200/FlowForge-AI/actions/workflows/ci.yml)

**Distributed job processing, DAG workflow orchestration and optional intelligent operations assistance.**

A local-first Java 21 / Spring Boot 3.5 portfolio project with PostgreSQL as the execution authority, RabbitMQ as the work transport, a transactional outbox and fenced worker leases. The included operations dashboard runs from the Java server; no Node development server is needed.

> Development reference implementation, not a production SaaS. The source, automated tests and optional advisor are included. See `docs/TEST_REPORT.md` for exactly what was executed and what remains unverified.

### Cloud demo staging

A separate opt-in synthetic sandbox is available for deployment testing. See [cloud demo staging and release gates](docs/CLOUD_DEPLOYMENT.md). Public hosting is not yet approved; the existing local setup is unchanged.

## 1. Run with Docker

Prerequisites: Java **21**, Docker Desktop running with Linux containers, and Maven 3.9+ if building the source. Verify with:

```powershell
java -version
docker version
docker compose version
mvn -version
```

Unzip the project and open its root in Cursor or PowerShell. If the archive contains the packaged JAR, Maven is not needed for the first start.

```powershell
powershell -ExecutionPolicy Bypass -File .\start-local.ps1
```

The script starts PostgreSQL and RabbitMQ, creates a random local API key on first launch, and starts Java. It prints the URL and API key in your terminal. Open **http://localhost:8080**, then paste that key into the Connect box. The generated key is saved only in the ignored local file `.flowforge-local-key`. Do not share or commit that file.

Try the following:

1. Submit **Data transform** with the default payload. Inspect the completed result.
2. Submit **Retry demonstration** with `{"failUntilAttempt":1}` and max attempts 3. The second attempt should complete.
3. In Workflows, load the example, create it, start a run, and inspect its four steps.
4. Inspect Outbox entries and attempt history.

![Operations dashboard](docs/dashboard.png)

Stop the Java service with Ctrl+C. To stop containers without deleting data:

```powershell
docker compose stop
```

Start again with the same script. Do **not** use `docker compose down -v` unless you intend to delete all local database and broker data.

### Run manually / build from source

```powershell
docker compose up -d --wait postgres rabbitmq
$env:FLOWFORGE_API_KEY = "<your own random 32+ character secret>"
mvn -B -DskipTests package
java -Xms128m -Xmx384m -XX:+UseG1GC -jar target/flowforge-api-1.0.0-SNAPSHOT.jar
```

Replace the placeholder with a strong random key (or use the startup script). On macOS/Linux use `./start-local.sh`. Docker binds services to loopback; the Java API binds to 127.0.0.1 by default. The supplied DB/broker credentials are local development defaults only. If overriding the credentials, export matching `FLOWFORGE_DB_PASSWORD` and `FLOWFORGE_RABBIT_PASSWORD` before Compose and Java launch. Never expose this setup to the public internet.

### Memory profile

PostgreSQL: 256 MiB container cap; RabbitMQ: 256 MiB cap; Java heap: 384 MiB max. These are settings, not a measured total RAM guarantee. Native JVM memory, Docker Desktop/WSL, the OS, and IDE/browser use additional memory. Start only the two core containers, close unused applications, and measure actual usage with `docker stats` and Task Manager. Running IDE, Maven test JVMs, Docker services, and AI/ML simultaneously can exceed 4 GB. The RabbitMQ management plugin might need more memory on a particular host. Do not enable observability and ML together until you have measured.

## 2. Architecture

```mermaid
flowchart LR
 UI[Operations dashboard] --> API[Spring Boot REST API]
 API --> DB[(PostgreSQL)]
 DB --> PUB[Outbox publisher]
 PUB --> RMQ[RabbitMQ work queue]
 RMQ --> WORK[Worker with lease]
 WORK --> DB
 DB --> REC[Lease and claim recovery]
 DB --> DAG[DAG scheduler]
 API -. redacted signals .-> AI[Optional FastAPI advisor]
 API --> MET[Actuator metrics]
```

- A job submission and its outbox event commit in a single transaction.
- The publisher claims one due event with `FOR UPDATE SKIP LOCKED`, commits, sends a persistent RabbitMQ message, then waits for the correlated confirmation. Mandatory returns never count as successful routing. Ambiguous confirms may duplicate deliveries.
- Each dispatch has a database generation. Old-generation messages cannot trigger new retry attempts. Worker attempts are counted once, on atomic claim.
- Workers heartbeat every 10 seconds; leases last 30 seconds. The token, owner, version and expiration fence subsequent writes. Reclamation is performed by an independent database sweep; expired attempts close before new dispatch.
- Retry scheduling is in PostgreSQL, using `available_at` and a 2-second exponential base, bounded 300-second cap, jitter and a new dedupe key per transition. No chained TTL retry queues.
- ACK happens after the job transition commits. There is no exactly-once execution guarantee.
- The DAG engine validates cycles and unknown dependencies, persists all steps, schedules ready branches, and waits for dependencies. A failed branch cancels unscheduled steps after the failure is observed. Active branches may finish. Each step has explicit input; outputs are not implicitly piped to another step.
- Users and resources are team-scoped. Database FKs prove job/run/step relationships. API keys carry a tenant scope; resource lookup always filters by team. This does not implement enterprise authentication or RLS.

## 3. Implemented job types

| Type | Payload | Behavior |
|---|---|---|
| `echo` | Any JSON object | Returns a copy of the object |
| `data-transform` | `{"text":"abc","operation":"uppercase"}` | Pure transform; uppercase, lowercase, trim or reverse |
| `demo-failure` | `{"failUntilAttempt":1}` | Fails transiently until the specified attempt threshold, then succeeds |

The handlers are deliberately deterministic or pure. Arbitrary scripts, file/network access, email or payment side effects are not enabled. The `idempotent_actions` table provides schema support for a future external-provider integration. Such integrations must prove provider idempotency or retain UNCERTAIN outcomes for reconciliation; they cannot be added by blindly retrying external side effects.

## 4. API quick reference

All `/api/*` endpoints require `X-API-Key`. JSON requests require `Content-Type: application/json`. Use the dashboard or PowerShell `Invoke-RestMethod`.

| Method | Endpoint | Purpose |
|---|---|---|
| POST | /api/jobs | Submit; optional Idempotency-Key header |
| GET | /api/jobs | Latest 100 team jobs |
| GET | /api/jobs/{id} | Job details |
| GET | /api/jobs/{id}/attempts | Execution history |
| POST | /api/jobs/{id}/cancel | Cancel a non-terminal job |
| POST | /api/jobs/{id}/recover | Recover exhausted dispatch (body: {"requestId":"UUID"}) |
| GET | /api/stats | Job counts by status |
| GET | /api/outbox | Latest 100 team outbox events |
| POST | /api/workflows | Create immutable DAG definition |
| GET | /api/workflows | List team workflows |
| POST | /api/workflows/{id}/runs | Start run |
| GET | /api/runs | List team runs |
| GET | /api/runs/{id}/steps | Step execution states |
| GET | /api/jobs/{id}/analysis | Optional advisor |
| GET | /actuator/health | Service health |
| GET | /actuator/prometheus | JVM/runtime metrics |

Submission example:

```powershell
$env:FLOWFORGE_API_KEY = (Get-Content -Raw .flowforge-local-key).Trim()
$headers = @{"X-API-Key"=$env:FLOWFORGE_API_KEY; "Idempotency-Key"="demo-001"}
$body = @{type="data-transform"; payload=@{text="FlowForge"; operation="uppercase"}; maxAttempts=3; timeoutSeconds=30} | ConvertTo-Json
Invoke-RestMethod -Method Post -Uri http://localhost:8080/api/jobs -Headers $headers -ContentType "application/json" -Body $body
```

Same idempotency key + same normalized request returns the original job ID; a conflicting request returns HTTP 409. A different team can use the same key. `ops/smoke.ps1` demonstrates a job that fails once then completes. For multi-tenant tests, creating users/teams/keys is currently done by a trusted administrator, not a public registration API.

## 5. Optional AI / ML service

Keep this off during core setup. In a second terminal, from the project root:

```powershell
cd ai
py -3.12 -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements.txt
python -m uvicorn main:app --host 127.0.0.1 --port 8001
```

Before starting the Java server in its own terminal set:

```powershell
$env:FLOWFORGE_AI_URL = "http://127.0.0.1:8001"
```

Use the job detail's **Analyze failure** button. The advisor uses rules without network or API keys. Only status, attempt counts and failure category leave the Java API; job payloads and results are not sent.

Optional LLM: configure `FLOWFORGE_LLM_ENDPOINT` (a trusted OpenAI-compatible chat completions URL), `FLOWFORGE_LLM_MODEL` and `FLOWFORGE_LLM_KEY` in the Python terminal. No provider is configured by default. The request contains only operational signals. If the provider fails or returns invalid JSON, deterministic rules are used. Do not treat hypotheses as verified root causes.

FastAPI docs: http://127.0.0.1:8001/docs

- `POST /analyze`: rule or optional LLM advice.
- `POST /anomalies`: robust median absolute deviation statistical anomaly flag. Give 8–1000 historical durations and a candidate duration.
- `POST /ml/anomalies`: optional Isolation Forest + MAD, after `pip install -r requirements-ml.txt`. At least 20 historical observations. A demonstration model, not calibrated for production decisions.
- `POST /draft-workflow`: constrained natural-language requests using trim, uppercase, lowercase and reverse produce a reviewable workflow definition; paste the returned definition into the dashboard. It does not execute arbitrary prompts or code.

## 6. Tests

```powershell
mvn -B -Dtest=CoreIntegrationTests test
```

Testcontainers starts a disposable PostgreSQL 15 instance. Use a separate disposable database named `flowforge_test` if you cannot run Testcontainers; the suite truncates its job/workflow data.

```powershell
$env:FLOWFORGE_TEST_DB_URL = "jdbc:postgresql://localhost:5432/flowforge_test"
$env:FLOWFORGE_TEST_DB_USER = "flowforge"
$env:FLOWFORGE_TEST_DB_PASSWORD = "flowforge"
mvn -B -Dtest=CoreIntegrationTests test
```

For live broker tests, start a separate development/test broker and use the disposable DB. The tests publish actual messages. Do not run against a production queue or while a normal FlowForge instance is connected.

```powershell
$env:FLOWFORGE_BROKER_TESTS = "true"
mvn -B -Dtest=BrokerIntegrationTests test
```

Advisor tests: `cd ai; python -m unittest -v test_main.py`. The ML test skips if scikit-learn is omitted. GitHub Actions are supplied for isolated core, broker and advisor jobs.

## 7. Optional observability

`docker compose --profile observability up -d` adds Prometheus and Grafana. To scrape the host API from containers, explicitly set `FLOWFORGE_BIND=0.0.0.0` **only on a trusted local environment with a firewall** and restart Java. Do not publicly expose the development API/metrics. Prometheus is at http://localhost:9090 and Grafana at http://localhost:3001. Configure Grafana's Prometheus datasource at http://prometheus:9090. The stack is optional and was not needed for core operation. Default metrics are framework/JVM/HTTP metrics, not a complete production monitoring suite.

## 8. Important boundaries and next steps

This implementation uses a lightweight static dashboard instead of a separate React build to avoid another development server on the 4 GB machine. Redis is not required for correctness and is not implemented. A production-grade JWT/user login, API key lifecycle UI, RLS, TLS, rate limits, secrets management, workflow version editing, output piping, durable workflow cancellation, event retention, multi-node deployment and provider reconciliation are not included. Workflow hard deletion is blocked when referenced jobs exist; prefer retaining history/archiving. See the ADR and test report.

**No infrastructure deployment or reliability guarantee is implied by the test results.** Validate the exact Compose images, machine RAM, long-running outages, and recovery behavior before any real usage.

## Native Windows setup (without Docker)

FlowForge AI also supports native Windows execution using:

- Java 21
- PostgreSQL 15
- RabbitMQ with compatible Erlang OTP
- Python 3.12
- Maven 3.9+ for compiling from source

Create a PostgreSQL database and login named `flowforge`.
Create a RabbitMQ user named `flowforge` with permissions
on the local development virtual host `/`.

For a fresh source checkout, build the application:

```powershell
mvn -B -DskipTests package
New-Item -ItemType Directory -Force dist | Out-Null
Copy-Item target\flowforge-api-1.0.0-SNAPSHOT.jar dist\flowforge-api.jar
```

Prepare the Python advisor:

```powershell
py -3.12 -m venv ai\.venv
.\ai\.venv\Scripts\python.exe -m pip install -r ai\requirements.txt
```

Create a random local API key if one does not exist:

```powershell
if (-not (Test-Path ".flowforge-local-key")) {
    $bytes = New-Object byte[] 32
    $rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
    try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
    ([BitConverter]::ToString($bytes) -replace "-", "").ToLowerInvariant() |
        Set-Content -NoNewline ".flowforge-local-key"
}
```

With PostgreSQL and RabbitMQ services running, start FlowForge:

```powershell
.\start-flowforge.ps1
```

On first launch, enter the database and broker passwords.
After successful health and authentication checks, credentials
are saved locally using Windows DPAPI.

The launcher starts Java and Python, copies the API key to
the clipboard, and opens the dashboard.

Dashboard: http://localhost:8080

To update saved credentials:

```powershell
.\start-flowforge.ps1 -ResetCredentials
```

Press Ctrl+C to stop the application.

Local credentials, API keys, compiled artifacts and virtual
environments are excluded from version control. This launcher
is intended for local development, not production deployment.
