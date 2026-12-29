"""Require a complete combined runtime inventory and zero HIGH/CRITICAL findings."""
import json
import sys
from pathlib import Path

report = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
results = report.get("Results") or []
packages = [p for r in results for p in (r.get("Packages") or [])]
names = {p["Name"].lower().rsplit(":", 1)[-1] for p in packages}
required = {"spring-boot", "fastapi", "starlette", "uvicorn", "pydantic", "musl"}
missing = sorted(required - names)
findings = [v for r in results for v in (r.get("Vulnerabilities") or [])
            if v.get("Severity", "").upper() in {"HIGH", "CRITICAL"}]
print(f"Runtime packages: {len(packages)}; HIGH/CRITICAL: {len(findings)}")
if missing:
    print("Missing expected inventory:", ", ".join(missing))
for v in findings:
    print(v.get("Severity"), v.get("VulnerabilityID"), v.get("PkgName"), v.get("InstalledVersion"), "->", v.get("FixedVersion") or "no fix listed")
if not results or missing or findings:
    raise SystemExit("BLOCKED — incomplete inventory or security findings")
print("PASS — combined runtime inventory contains Java, Python and OS packages; no HIGH/CRITICAL findings")
