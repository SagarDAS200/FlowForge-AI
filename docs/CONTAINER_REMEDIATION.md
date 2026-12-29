# Runtime container remediation candidate

Baseline: cloud-security-review commit 2970abe. Its FlowForge CI, Cloud demo
smoke and Python security jobs passed. This is a new staging candidate, **not
a verified release**. No production deployment or public port changes.

## Evidence: runtime-security-reports.zip

The artifact contains five image inventories and one Maven inventory.

| Image / inventory | OS findings (HIGH/CRITICAL combined) | Embedded binary findings | Total HIGH | Total CRITICAL |
|---|---:|---:|---:|---:|
| Maven runtime | 0 | 0 | 0 | 0 |
| Caddy 2.10 Alpine | 50 | 76 (usr/bin/caddy) | 119 | 7 |
| Python advisor (Debian 13.8) | 53 | 0 | 53 | 0 |
| Java API (Alpine 3.24.4) | 19 | 0 | 19 | 0 |
| PostgreSQL 15 Alpine | 3 | 30 (usr/local/bin/gosu) | 32 | 1 |
| RabbitMQ 4.4 Alpine | 3 | 0 | 3 | 0 |

226 HIGH and 8 CRITICAL report entries, not necessarily unique CVEs.
The advisor has 53 Debian package findings with no listed fix; Caddy also
has one no-listed-fix finding in go-jose/v3. The 30 PostgreSQL image Go
findings are in its gosu privilege-dropping helper, not PostgreSQL itself.
The artifact lists gosu 1.20, built with Go 1.24.6. Go stdlib fixes in the
reports extend through Go 1.27.5 or 1.26.12. Image findings can include code
that is unreachable in this deployment; reachability is not assumed and
the gate remains strict.

## Changes

* All runtime images now get an explicit Alpine package upgrade. API stays
  on Java 21, PostgreSQL stays on major 15 and RabbitMQ stays on 4.4.
* Advisor changes from Debian slim to Python 3.12 Alpine 3.25. The already
  passing application requirements are unchanged. Binary-only wheels and
  import/pip checks are intentional; no unreviewed compiler or source
  dependency fallback. The build can fail if a compatible wheel is missing.
* PostgreSQL keeps its official entrypoint, DB initialization, storage and
  role semantics. Rebuild gosu from upstream 1.20 release revision 29b939a
  on the pinned Go 1.27.5 toolchain. Validate the compiler and real UID/GID
  drop at build time. No change of the privilege-dropping implementation.
* For Caddy use published 2.11.9 Alpine and xcaddy builder images. Compile
  the standard Caddy module set at v2.11.9 with Go 1.27.5. The Go toolchain
  and source dependencies use Go's normal checksum verification. Preserve
  Caddy's official image configuration, port capability and version check.
  This targets the old Caddy and Go findings, but newer Caddy's transitive
  dependencies must still be scanned; the unresolved v3 jose finding must
  not be assumed gone.
* Both CI workflows build all five cloud runtime images with fresh base
  pulls and no build cache. The Trivy job scans all five Compose image
  names plus the Maven inventory. The smoke job starts its newly built
  stack without rebuilding. Increased timeouts allow the source builds.
  Both workflows still use disposable isolated credentials.
* The high/critical failure policy, dependency inventory requirements,
  Python audit, network isolation, quotas, existing job/workflow tests,
  private host bindings, and all native/local development files are retained.
  No ignore list, exclusions, disablement or severity reductions.
* The previous tmpfs mount parsing fix remains as a single quoted mount
  per service. The prior foreign-key fixture fix is not touched.

## Verification and release decision

This packaging workspace has no Docker daemon. Only static configuration,
archive and security-gate checks were executed here. GitHub Actions must
prove the builds, imports, runtime behavior and new scan inventories.
Alpine repositories and base tags can change. A fresh patch is not proof
that every fixed package is available on a given Alpine branch. Go and
dependency updates can reveal additional vulnerabilities.

Do not merge or deploy until FlowForge CI, Cloud demo smoke and both
Security scan jobs pass. If the runtime report is still red, download the
new artifact and inspect the remaining finding(s), especially embedded
Caddy dependencies, and keep the release blocked. The smoke and scan are
independent builds; before deploying, publish or transfer the final
verified images by immutable digest, scan those exact images and test the
actual release stack. No secrets, host data or local API key in this ZIP.

Official references:
- https://hub.docker.com/_/caddy
- https://github.com/caddyserver/caddy/releases/tag/v2.11.9
- https://caddyserver.com/docs/build
- https://github.com/tianon/gosu/releases
- https://go.dev/doc/devel/release
- https://hub.docker.com/_/golang
- https://hub.docker.com/_/python/tags?name=3.12
- https://docs.docker.com/reference/cli/docker/compose/build/
