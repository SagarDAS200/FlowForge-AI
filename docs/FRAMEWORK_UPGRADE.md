# Spring Boot framework upgrade candidate

## Scope and baseline

Starting point: cloud-demo-staging commit 272fd84 (core, broker, advisor and
cloud smoke workflows all reported success in GitHub Actions). The staging
Compose tmpfs and SQL fixture transaction fixes are not included or replaced.

Candidate changes:
- Spring Boot 4.1.4 (released 2026-12-17); Java stays at 21.
- Use Spring Boot's MVC, MVC test and Flyway starters.
- Use Boot-managed Testcontainers 2.x coordinates and the current PostgreSQL
  container class instead of overriding Testcontainers with 1.21.4.
- Use the AMQP confirmation record accessor while preserving the mandatory-return
  check and the outbox confirmation logic.
- Move error response controls to the Spring Boot 4 property namespace.
- Temporarily keep Jackson 2 with the official compatibility module and MVC
  converter selection. This avoids intentionally changing stored JSON and
  canonical request hashes during the framework transition. The compatibility
  module is deprecated; a tested Jackson 3 migration is a follow-up.
- No SQL migration change, credential change, deployment exposure change, or
  replacement of the existing local dist JAR. Rebuild the JAR before using this
  candidate locally; the existing packaged JAR is not this upgrade.

## Verification and release gates

The candidate was statically checked, not compiled or executed against Boot
4.1.4 in the packaging workspace because the new Maven dependencies are not
available there. The green previous CI results do not verify this candidate.
Run FlowForge CI and Cloud demo smoke on this exact candidate; fix failures
rather than skipping tests. Verify health, metrics, browser behavior, advisor,
outbox, retry, isolation and quotas. Perform dependency and image scans and
resolve actionable vulnerabilities before public binding.

Keep the cloud edge loopback-only until these gates and the target-host
security checks in CLOUD_DEPLOYMENT.md have passed.

References:
- https://spring.io/blog/ (Spring Boot 4.1.4 release on December 17, 2026)
- https://github.com/spring-projects/spring-boot/wiki/Spring-Boot-4.0-Migration-Guide
- https://docs.spring.io/spring-boot/4.1/reference/features/json.html
- https://docs.spring.io/spring-boot/4.1/appendix/application-properties/index.html
- https://docs.spring.io/spring-boot/4.1/appendix/dependency-versions/coordinates.html
- https://java.testcontainers.org/modules/databases/postgres/
