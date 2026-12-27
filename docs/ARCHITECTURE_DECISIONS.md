# Architecture decisions and implementation contract

Baseline: the user's FlowForge AI v1.4 corrected authority layer and Milestone 1 latest SQL. No earlier superseded code is copied as-is. The implementation intentionally preserves the core behavior and makes these corrections:

| Decision | Implementation and rationale |
|---|---|
| Schema | 16 tables, 7 enums; Flyway V1 owns schema. This is a replacement initial migration for a fresh database, never overwrite V1 in an already-migrated DB. |
| Tenant integrity | Jobs use composite FK (team, workflow), then (workflow, run) and (workflow, step). A check makes all three workflow IDs null or all present, closing SQL's MATCH SIMPLE null bypass. Run parent links are scoped to team. Step execution can only reference a job with exactly the same workflow/run/step tuple. |
| Deletion | Archive/retain instead of hard-deleting workflows with jobs. This deliberately changes the previous SET NULL design, which conflicted with tenant consistency and reproducible audit history. Worker FKs use RESTRICT, including historical attempts. |
| Membership | Single role source in team_members. Deferred primary-membership FK allows the two rows to be inserted atomically. Workflow creator references team membership. Historical creators block membership deletion; a later lifecycle design can add inactive membership. |
| Worker fencing | Running requires all lease fields, non-running requires none. Execution history requires worker/token. Claims increment attempt_count once. Expired leases are failed/retried by the database recovery sweep, not by trusting a stale broker delivery. Generation prevents old ACK-lost messages from triggering a new attempt prematurely. |
| Outbox | Unique global dedupe_key, a separate UUID per publish claim, stable message ID per event. A bounded failure count increments on publish failure or stale-claim recovery. Claim fields and published_at match state. Global pending index leads by available_at. |
| Job types | Only safe pure handlers are enabled (echo, data transform, retry demonstration). External handlers and arbitrary scripts were intentionally excluded. Job types are referenced data, not dynamically reflected classes. |
| Side effects | The idempotent_actions schema is tenant/job-scoped with reserved/completed/failed/uncertain. No side-effect handler implemented. A future provider adapter must use stable keys, preserve ambiguous outcomes, and reconcile before replay. |
| Workflow | Immutable DAG; validated by service, persisted step dependency UUID array. The DB itself does not validate the array graph; no direct SQL mutation interface is exposed. Workflow scheduling locks run row, schedules ready steps transactionally with job outbox records, and reconciles completed jobs. No conditional branches or dynamic output piping. |
| Auth | Local API-key bootstrap, SHA-256 of a high-entropy secret, tenant-aware queries; no password login, no public signup. A different bootstrap key creates a new tenant (does not revoke old keys). API key permissions currently only support wildcard; future RBAC/key rotation needed. |
| UI | Single-server dependency-free dashboard, safe DOM textContent rendering, in-memory API key and polling. No React/WebSockets in this version. |
| Advisor | Optional Python FastAPI, local rules and robust statistics, optional Isolation Forest and optional administrator-configured LLM call on redacted operational signals. No unreviewed autonomous execution. |
| Deployment | Java local, PostgreSQL + RabbitMQ Compose core only, metrics optional. Docker cap estimates not verified on the user's 4 GB Windows hardware. |

## Reliability boundary

Claiming is single-winner while a lease is valid, not globally exactly once. Broker delivery may be repeated. A job may execute multiple times across failure or lease expiry. Database transitions are transactional/fenced. Broker confirms are bounded and correlated, not a distributed transaction. The dispatch-generation check prevents an old event from starting the next logical attempt. Scheduled recovery is essential because a valid duplicate may be ACKed and there may be no further delivery after the winning worker crashes.

If publish confirmation arrives after claim expiry, the update is rejected; recovery can republish. A routed ACK may occur after the worker has already claimed or completed; the publisher conditionally marks only matching pending/retrying jobs queued. On exhaustion the old event is retained as skipped and the matching unclaimed job becomes dead_lettered with failure_kind=outbox. Recovery requires the original job, remaining budget and a unique client recovery request UUID.

## Transaction boundaries

- Submit: job, outbox and audit in one transaction.
- Claim outbox: select/lock, update/return token, commit; no network call under DB locks.
- Claim job: atomic UPDATE and attempt insertion in one transaction.
- Finish/failure: lock and fence job, update attempt and job, append retry or dead-letter event, audit and commit. Delivery ACK after service returns.
- Recover expired job/event: row selection with SKIP LOCKED, transition and new event (when needed) in same transaction.
- Workflow start/schedule: run and step records, jobs and outbox in transactions; each reconciliation locks one run.
- Manual recovery: job lock, dedupe request, conditional re-arm and event/audit in one transaction.

## Security and production gap

Local credentials and loopback binding are intentional. No deployment to a public endpoint. For production, introduce real authentication/authorization, per-user actor identity, role and token management, encrypted transports, resource limits, tenant-level RLS or reviewed query policy, rate limiting, safe provider integrations, key rotation and separate monitoring credentials. Audit actor membership for historical records and polymorphic data requires further review. No dependency vulnerability scan has been completed. Pin maintained patch releases, image digests and run security/load/failure-injection testing before real deployment.
