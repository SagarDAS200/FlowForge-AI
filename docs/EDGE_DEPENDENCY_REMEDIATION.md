# Edge dependency remediation candidate

Baseline: cloud-container-remediation, commit b2f46ec as shown in GitHub
Actions. Runtime security scan #3 built and scanned all five images.
The result was 4 HIGH, 0 CRITICAL (previously 226 HIGH, 8 CRITICAL).
Maven runtime, Java API, Python advisor, PostgreSQL and RabbitMQ inventories
had zero HIGH/CRITICAL findings. Python security passed.
Latest Cloud demo smoke and FlowForge CI status should also be confirmed.

## Remaining Caddy findings from scan #3

| Vulnerability | Binary dependency | Previous | Target |
|---|---|---|---|
| CVE-2026-116587 | github.com/go-jose/go-jose/v3 | v3.0.5 | Remove v3 via upstream v4 migration |
| CVE-2026-116591 | github.com/klauspost/compress | v1.20.1 | v1.20.3 (at least v1.20.2) |
| CVE-2026-78661 | golang.org/x/net | v0.60.0 | v0.65.0 (at least v0.62.0) |
| CVE-2026-97044 | golang.org/x/net | v0.60.0 | v0.65.0 (at least v0.64.0) |

GitHub advisory GHSA-mgcc-cww5-fp2q states that no fixed v3 release exists.
The supported v4 line has a fix from v4.1.6. Do not replace a v3 import
path with a v4 module: that is a breaking major-version change.

Upstream Caddy PR #8368 (merged Nov 6) removed the v3 dependency via a
Smallstep update, and upgraded compress to v1.20.3. PR #8551 (merged Dec 19)
updated Smallstep certificates to v0.31.0, go.step.sm/crypto to v0.96.0 and
x/net to v0.65.0. Both PRs modify only go.mod and go.sum, establishing an
upstream migration path without modifying Caddy source code.

## Candidate implementation

Keep the v2.11.9 stable core and standard module import list. Build it as
a dependency in a small Go module with the upstream dependency versions
above (and go-jose/v4 v4.1.9). This is a custom backport-style build,
not the officially distributed 2.11.9 binary or the entire upstream
master branch. Go's normal version selection and checksum checks apply;
there is no cross-major replacement, no ignore and no Trivy policy change.
The build prints its actual module metadata, checks the compiler and core
version, requires the targeted compression/network versions and rejects
a binary that still includes go-jose v3.

Other images, source, local Windows configuration, private networking,
rate limits, ports and the Caddyfile are not changed. The original
HTTP workflow checks continue; added an isolated HTTPS smoke test at the
end of the existing workflow. It uses the CI-only local CA from Caddy
and verifies TLS with curl --cacert (not --insecure). It neither
publishes any port externally nor verifies public DNS/ACME issuance.

## Release gates

Static checks only in the packaging workspace; Docker and the exact Go
compiler/dependency resolver are unavailable here. The stable core plus
the newer dependency versions is a candidate, not a verified build.
The exact version guard may fail if the resolved graph requires a higher
version; review the output rather than loosening the security checks.
GitHub Actions must prove all builds, functional tests, the added TLS
smoke, and both security jobs pass. Do not deploy on a failed or partial
scan. Before actual deployment, pin/publish immutable release image
identities, scan those exact images and test actual HTTPS/DNS.

Sources:
- https://github.com/advisories/GHSA-mgcc-cww5-fp2q
- https://github.com/caddyserver/caddy/pull/8368
- https://github.com/caddyserver/caddy/pull/8551
- https://caddyserver.com/docs/build
- https://caddyserver.com/docs/automatic-https
