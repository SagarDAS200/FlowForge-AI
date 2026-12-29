"""Fail closed on incomplete inventories or findings; retain raw reports for review."""
from pathlib import Path
import argparse
import json
import os


def load(path):
    with path.open(encoding="utf-8") as report:
        return json.load(report)


def publish_summary(lines):
    print("\n".join(lines))
    if summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary, "a", encoding="utf-8") as stream:
            stream.write("\n".join(lines) + "\n")


def trivy_gate(directory):
    maven = directory / "maven-runtime.json"
    images = sorted(directory.glob("image-*.json"))
    lines = ["## Runtime vulnerability scan", "",
             "| Report | Packages | High | Critical |",
             "|---|---:|---:|---:|"]
    blocked = len(images) != 5 or not maven.is_file()
    errors = []
    if blocked:
        errors.append("Expected one Maven report and five image reports.")
    inventories = {"maven": False, "api": False, "advisor": False}
    for path in [maven, *images]:
        # Report every valid scan even when another report is absent or incomplete.
        # Missing inventory remains a hard failure, not a passed scan.
        try:
            report = load(path)
            results = report.get("Results")
            if not isinstance(results, list) or not results:
                raise ValueError("No scan results")
            packages = [p for result in results for p in (result.get("Packages") or [])]
            names = {p["Name"].lower().rsplit(":", 1)[-1] for p in packages}
            if not names:
                raise ValueError("No package inventory")
        except (OSError, ValueError, KeyError, TypeError, AttributeError) as exc:
            blocked = True
            errors.append(f"{path.name}: {exc}")
            lines.append(f"| {path.stem} | Incomplete | — | — |")
            continue
        if path == maven:
            inventories["maven"] = "spring-boot" in names
        elif path.name.startswith("image-flowforge-cloud-demo-api"):
            inventories["api"] = "spring-boot" in names
        elif path.name.startswith("image-flowforge-cloud-demo-advisor"):
            inventories["advisor"] = {"fastapi", "starlette"}.issubset(names)
        findings = [
            v for result in results for v in (result.get("Vulnerabilities") or [])
            if v.get("Severity", "").upper() in {"HIGH", "CRITICAL"}
        ]
        high = sum(v["Severity"].upper() == "HIGH" for v in findings)
        critical = len(findings) - high
        blocked |= bool(findings)
        lines.append(f"| {path.stem} | {len(packages)} | {high} | {critical} |")
        for v in findings[:20]:
            print(f"{path.stem}: {v.get('Severity')} {v.get('VulnerabilityID')} "
                  f"{v.get('PkgName')} {v.get('InstalledVersion')} -> "
                  f"{v.get('FixedVersion') or 'no listed fix'}")
        if len(findings) > 20:
            print(f"{len(findings) - 20} more findings in the report artifact")
    lines += ["", "Counts are per report; duplicate findings across reports are possible."]
    lines.extend(f"- BLOCKED: {error}" for error in errors)
    for name, present in inventories.items():
        if not present:
            blocked = True
            lines.append(f"- BLOCKED: expected {name} dependency inventory missing.")
    lines.append("**BLOCKED — remediation or inventory validation required.**" if blocked
                 else "**PASS — no high or critical findings in the scanned inventory.**")
    publish_summary(lines)
    return int(blocked)


def pip_gate(directory):
    lines = ["## Python dependency audit", "",
             "| Requirements | Packages | Known vulnerabilities | Skipped packages |",
             "|---|---:|---:|---:|"]
    blocked = False
    for filename in ("python-runtime.json", "python-ml.json"):
        data = load(directory / filename)
        dependencies = data["dependencies"]
        if not isinstance(dependencies, list) or not dependencies:
            raise ValueError(f"Empty audit: {filename}")
        names = {str(dep.get("name", "")).lower().replace("_", "-") for dep in dependencies}
        if not {"fastapi", "starlette", "uvicorn", "httpx", "pydantic"}.issubset(names):
            raise ValueError(f"Expected runtime dependencies missing from {filename}")
        if filename == "python-ml.json" and "scikit-learn" not in names:
            raise ValueError("Optional ML dependencies missing from audit")
        skipped = [dep for dep in dependencies if dep.get("skip_reason")]
        findings = [(dep, v) for dep in dependencies for v in (dep.get("vulns") or [])]
        blocked |= bool(findings or skipped)
        lines.append(f"| {filename} | {len(dependencies)} | {len(findings)} | {len(skipped)} |")
        for dep, v in findings[:30]:
            print(f"{filename}: {v.get('id')} {dep.get('name')} {dep.get('version')} -> "
                  f"{', '.join(v.get('fix_versions') or []) or 'no listed fix'}")
    lines += ["", "**BLOCKED — findings or skipped packages require review.**" if blocked
              else "**PASS — no known vulnerabilities reported for the audited Python trees.**"]
    publish_summary(lines)
    return int(blocked)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scanner", choices=["trivy", "pip"])
    parser.add_argument("report_dir", type=Path)
    args = parser.parse_args()
    try:
        raise SystemExit((trivy_gate if args.scanner == "trivy" else pip_gate)(args.report_dir))
    except (OSError, ValueError, KeyError, TypeError) as exc:
        print(f"Security scan incomplete: {exc}")
        raise SystemExit(1)
