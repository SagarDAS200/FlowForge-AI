# Instructions for Claude / Cursor

This repository is a working FlowForge AI development implementation. Read README.md, docs/ARCHITECTURE_DECISIONS.md and docs/TEST_REPORT.md first. Do not regenerate the project from design review snippets.

**User context:** Windows, 4 GB RAM. Keep the default profile Java + PostgreSQL + RabbitMQ, and only enable optional services after measuring. Use Java 21 and Spring Boot 3.5.x; keep Flyway as the sole schema owner.

1. Extract this ZIP into a new folder. Do not replace an already-applied Flyway V1 file in an existing database. If a prior schema exists, use a fresh local database or write a reviewed forward migration.
2. Follow the Windows startup instructions. Verify the exact Compose images and run the smoke test. Do not claim tests passed without actual logs.
3. Run CoreIntegrationTests on a disposable DB, then BrokerIntegrationTests with a dedicated broker/DB. Run AI tests separately.
4. Preserve the transaction boundaries, dispatch generation, outbox dedupe, lease+version fencing, tenant-aware FK checks, bounded retries and ACK-after-commit policy.
5. Improve the project in small tested changes. Do not remove safety guards or add direct worker-to-broker retry publishing. Implement external providers only with provider idempotency/reconciliation; never treat RESERVED or UNCERTAIN as success.
6. Address the production gaps in the ADR only when needed, with measured tests and documented tradeoffs. Keep the original source and tests as the baseline.
