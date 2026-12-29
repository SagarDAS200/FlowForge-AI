# FlowForge AI — free, no-card public portfolio demo

This is an **isolated synthetic demo**, not an always-on production SLA. It is a
separate deployment route from the native Windows and Linux Compose versions.
Do not connect to a personal/production database, share credentials, or enable
paid AI endpoints.

## Architecture

One Render Free Docker web service (512 MiB) runs Spring Boot (Java 21) and the
lightweight Python FastAPI advisor. Python binds only to 127.0.0.1:8001; Render
terminates HTTPS at its edge, and Java handles the dashboard and public API.
Neon Free stores the durable jobs, workflows, audit log and demo quotas.
CloudAMQP Little Lemur provides the actual AMQP broker over TLS. These are
separate managed services, not containers operated by this repository.

The public API still permits only the fixed demo presets and synthetic tenant,
with durable rate/budget protections. The Render edge filter applies the
existing path allowlist and browser security headers without running Caddy; it
ignores the private Caddy IP header. Render may share a proxy source address, so
the IP bucket intentionally errs toward rate limiting more visitors rather
than allowing a spoofable address. Only `/healthz` is added for readiness;
actuator and the advisor remain inaccessible publicly. No LLM/ML dependencies
or paid APIs are activated. The default demo mutation budget is 12/day and
120 total. Rule-based advice remains real but is not a live LLM.

## Before publishing

1. Apply the ZIP to a fresh branch based on the green main commit (the previous
   cloud, framework and security upgrades must already be merged).
2. Keep all four workflows green on the branch and on main:
   FlowForge CI, Cloud demo smoke, Security scan, Render demo verification.
3. Render verification builds the exact Docker image, tests it against
   disposable TLS-enabled PostgreSQL and RabbitMQ at a 512 MiB/no-swap memory
   limit and 0.5 CPU, tests private tenant isolation, spoofed IP rejection,
   retries/DLQ/DAG/advisor, and checks persistent quota after restart.
   Trivy must produce a complete Java/Python/OS inventory with no HIGH/CRITICAL
   findings. A missing inventory or failing test is a release blocker.
4. ONLY after main checks pass, run **Render demo verification** manually on
   main with `publish` checked. It re-tests and scans, then pushes that same
   image to GHCR. Copy the digest from its job summary. The package must be
   public before attempting to deploy it to Render without registry secrets.
   Verify the published image is public; do not pay for registry services.
   Never deploy a mutable tag or rebuild an unscanned image.
5. Use a new Render **Free** web service in Singapore, from the verified public
   image by digest. Do not deploy the original GitHub repository's Dockerfile
   or use the Compose project in Render. Do not create paid disks/workers.
   Configure the health check path `/healthz`, and leave the provided HTTPS URL.

## Private environment variables (Render dashboard only)

| Name | Value |
|---|---|
| FLOWFORGE_DB_URL | `jdbc:postgresql://<Neon direct host>:5432/<database>?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory` |
| FLOWFORGE_DB_USER | dedicated Neon application role |
| FLOWFORGE_DB_PASSWORD | its randomly generated password of at least 24 characters |
| FLOWFORGE_RABBIT_HOST | CloudAMQP hostname, not a URL |
| FLOWFORGE_RABBIT_USER | dedicated CloudAMQP username |
| FLOWFORGE_RABBIT_PASSWORD | distinct randomly generated password of at least 24 characters |
| FLOWFORGE_RABBIT_VHOST | exact CloudAMQP virtual host (decoded name) |
| FLOWFORGE_DEMO_DAILY_LIMIT | `12` (optional) |
| FLOWFORGE_DEMO_TOTAL_LIMIT | `120` (optional) |

Use the dedicated, empty Neon project; give a non-superuser role ownership of
its own demo database or permission to create the application objects in its
schema for Flyway. Do not use a pooled URL for schema migration. Keep credentials
out of URL, repository, shell history, screenshots, CI arguments, and chats.
Neon's standard password can be shorter than the app's cloud safety requirement;
use a role with a password of at least 24 characters. If CloudAMQP's generated
password is shorter, rotate it using the instance's supported controls before
deploying. Keep passwords distinct. Never downgrade TLS verification or turn
off cloud safety to work around a startup error.

The Render profile enforces port 5671 and broker TLS with server validation.
The startup script forces the cloud/demo profile and loopback advisor and
disables paid LLM config. The URL must use verified TLS with Java's trust store.
The container runs unprivileged.

## Free-tier limitations and final smoke test

- Render sleeps after idle time, can restart, and free instance hours are shared
  per workspace (including any other active free services). It may suspend an app
  with excessive public-network traffic. No scripted keep-alives or paid upgrades.
- Neon has compute/storage/transfer quotas; the running app's recovery,
  dispatch and workflow polls consume compute and network. Reduced poll frequency
  is used only in the Render profile. CloudAMQP has message and queue quotas,
  and inactive free instances may be removed. Check dashboards and pause/delete
  the demo if a free limit is threatened.
- At 512 MiB, the actual runtime must fit in CI and later on Render. A successful
  CI test is not proof of reliable performance on Render's free CPU or connection
  limits. If live startup, memory or service quotas fail, do not call this a
  successful deployment. Stop and adjust the free configuration, not the plan.
- Managed provider infrastructure is not a locally built image; the repository
  scan covers the application image, while the providers manage their platforms.
- Test actual HTTPS from an anonymous browser, confirm demo status, check sample
  jobs/retry/DLQ/workflow, and verify advice and quota persistence. Never run the
  disposable test fixture or quota-exhaustion smoke suite against the real demo.
  Only then add the demo link to the README and resume.

Local preparation: shell syntax, new profile/workflow YAML and security gate
logic can be checked immediately. The exact container, managed connections,
resource cap, integration tests and current security scan require GitHub Actions
and a subsequent live check. This upgrade must not be treated as already tested.
