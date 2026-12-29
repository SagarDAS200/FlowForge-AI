# Security scanning before a public demo launch

Baseline: Spring Boot 4.1.4 candidate whose core, broker, advisor and isolated
cloud smoke workflows passed on the `cloud-framework-upgrade` branch.

The new **Security scan** workflow runs on push, pull request and manual
dispatch. It uses read-only repository permissions and does not deploy,
start containers, or use production credentials.

## Checks

- Trivy 0.77.0 (immutable upstream release; the checksum manifest is pinned
  to the official release digest before the binary checksum is verified).
- Resolved Maven runtime dependency JARs, including transitives.
- Five images from the cloud Compose stack: API, advisor, PostgreSQL,
  RabbitMQ and Caddy. Both application images are built from the actual
  deployment Dockerfiles. The scan records local image identities.
- PyPA pip-audit 2.10.1 on the resolved runtime Python requirements and the
  optional ML requirements, including transitive dependencies.
- Full JSON results are retained as GitHub Actions artifacts for 14 days.
  The job summary shows inventory and finding counts. No credentials are
  included in the artifact paths.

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
rescanned before deployment. The GitHub Actions job has not been executed
in the packaging workspace; the report gate's logic and workflow syntax
were checked locally. No existing compose, migration, or test files are
modified.

References:
- https://github.com/aquasecurity/trivy/releases/tag/v0.77.0
- https://trivy.dev/docs/latest/guide/coverage/language/java/
- https://github.com/pypa/pip-audit
