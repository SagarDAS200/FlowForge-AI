# Security scanning before a public demo launch

Baseline: Spring Boot 4.1.4 candidate whose core, broker, advisor and isolated
cloud smoke workflows passed on the `cloud-framework-upgrade` branch.

The new **Security scan** workflow runs on push, pull request and manual
dispatch. It uses read-only repository permissions and does not deploy,
start containers, or use production credentials.

## Checks

- Trivy 0.77.0 (immutable upstream release; the checksum manifest is pinned
  to the official release digest before the binary checksum is verified).
- Resolved Maven runtime dependency JARs, including transitives, using Trivy rootfs mode.
- Five images from the cloud Compose stack: API, advisor, PostgreSQL,
  RabbitMQ and Caddy. Both application images are built from the actual
  deployment Dockerfiles. The scan records local image identities.
- PyPA pip-audit 2.10.1 on the resolved runtime Python requirements and the
  optional ML requirements, including transitive dependencies.
- Full JSON results are retained as GitHub Actions artifacts for 14 days.
  The job summary shows inventory and finding counts. No credentials are
  included in the artifact paths.

## First scan and remediation candidate

The first Security scan run (commit 31eee77) correctly blocked Python:
pip-audit reported 14 entries in Starlette 0.46.2 for each requirements
tree. These overlap; they are not 28 distinct vulnerabilities. The same
run failed its Java gate because the original Trivy filesystem mode did not
produce JAR inventory. All five container scan steps completed, but the
gate stopped before summarizing their results.

This candidate uses Trivy rootfs mode for the resolved Maven JARs, keeps
the same high/critical policy, and allows the summary to display other
reports even if one inventory is incomplete. It pins FastAPI 0.170.1 and
Starlette 1.11.2, which is newer than the highest listed fixed version
(1.3.1), and updates Pydantic within major version 2 to 2.14.4 for
compatibility with the newer FastAPI. Uvicorn and HTTPX stay at their
prior pins. Both requirements trees inherit the Starlette pin. Missing
Starlette inventory is now an explicit failure. The new pins still need
a real dependency resolver, advisor tests, cloud smoke and security scan
in GitHub Actions; no vulnerability is being ignored.

## Release decision

A high or critical Trivy finding (including an unfixed finding), any
pip-audit finding, missing expected package inventory, skipped Python
package or scan failure blocks the corresponding security job. Fix
applicable vulnerabilities and re-run scans; do not skip a failing scanner.
An unfixed finding requires a documented risk review before release, not a
blanket ignore. Low/medium findings also remain visible in the JSON for
review. The counts can contain duplicates across images and dependencies.

The first scan is intended to find existing issues and may be red. It must
not be represented as a passed security review until it has actually run.

Limitations: known vulnerabilities only, not penetration testing or a
complete security assessment. Maven test-only dependencies and build-stage
images are not separately scanned. Mutable dependency and image tags can
change even after a passing scan; final release images must be pinned and
rescanned before deployment. The corrected GitHub Actions job has not been executed
in the packaging workspace; the report gate's logic and workflow syntax
were checked locally. No existing compose, migration, or functional test files are modified.

References:
- https://github.com/aquasecurity/trivy/releases/tag/v0.77.0
- https://trivy.dev/docs/latest/guide/coverage/language/java/
- https://github.com/pypa/pip-audit
- https://github.com/aquasecurity/trivy/discussions/9718
- https://pypi.org/project/fastapi/0.170.1/
- https://pypi.org/project/starlette/1.11.2/
- https://pypi.org/project/pydantic/2.14.4/
