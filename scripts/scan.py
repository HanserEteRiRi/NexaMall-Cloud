"""Verify CycloneDX inputs and evaluate the release gate against local images only."""
from collections import Counter
from datetime import datetime, timezone
import json
from pathlib import Path
import subprocess
import sys

from build_images import OUTPUT, ROOT, SERVICES, run

REPORTS = ROOT / "target/supply"


def require(test, message):
    if not test:
        raise ValueError(message)


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def assess(report, image=False):
    results = report["Results"]
    kinds = {section["Class"] for section in results}
    require("lang-pkgs" in kinds and (not image or "os-pkgs" in kinds), "Incomplete Trivy results")
    findings = [v for section in results for v in section.get("Vulnerabilities", [])]
    fixed = [v for v in findings if v.get("FixedVersion", "").strip()]
    return {"severity": dict(Counter(v["Severity"] for v in findings)),
            "fixable": dict(Counter(v["Severity"] for v in fixed)),
            "blocking": sorted({v["VulnerabilityID"] for v in fixed if v["Severity"] == "CRITICAL"})}


def self_test():
    row = {"VulnerabilityID": "OFFLINE-TEST", "Severity": "CRITICAL"}
    fixture = {"Results": [{"Class": "lang-pkgs", "Vulnerabilities": [row]}]}
    require(not assess(fixture)["blocking"], "Unfixed sample")
    row["FixedVersion"] = "2"
    require(assess(fixture)["blocking"] == ["OFFLINE-TEST"], "Fixable critical sample")
    row["Severity"] = "HIGH"
    require(not assess(fixture)["blocking"], "High sample")
    try:
        assess({"Results": []})
    except ValueError:
        print("Offline gate: pass, block and incomplete cases verified")
        return
    raise AssertionError("An empty scan passed")


def bom(path):
    document = read(path)
    require(document["bomFormat"] == "CycloneDX", str(path))
    parts = {c["name"]: c.get("version") for c in document["components"]}
    require(parts.get("spring-boot") and parts.get("grpc-core"), "Missing Java dependencies")
    return document["metadata"]["component"], parts


def trivy(kind, output, fmt, target):
    options = ["--image-src", "docker", "--skip-java-db-update"] if kind == "image" else []
    if fmt == "json" and kind == "image":
        options.extend(["--scanners", "vuln"])
    subprocess.run(["trivy", kind, "--disable-telemetry", "--quiet", "--skip-db-update", "--offline-scan",
                    *options, "--format", fmt, "--output", output, target], check=True, cwd=ROOT)


def scan(summary):
    version = json.loads(run("trivy", "version", "--format", "json"))
    summary["scanner"] = version
    for db in ("VulnerabilityDB", "JavaDB"):
        print(db, version[db]["UpdatedAt"], flush=True)
        require(datetime.fromisoformat(version[db]["NextUpdate"].replace("Z", "+00:00")) >
                datetime.now(timezone.utc), "Refresh expired " + db)
    java = REPORTS / "java.json"
    project, parts = bom(java)
    require(project["name"] == "nexamall" and all(parts.get(s + "-service") == project["version"]
                                                for s in SERVICES), "Missing service versions")
    output = REPORTS / "java-scan.json"
    trivy("sbom", output, "json", java)
    summary["java"] = dict(assess(read(output)), version=project["version"], components=len(parts))
    print("java", summary["java"], flush=True)
    for service in SERVICES:
        image = read(OUTPUT / (service + ".json"))
        image_id = image["id"]
        require(run("docker", "image", "inspect", "--format", "{{.Id}}", image["name"]) == image_id,
                "Image changed: " + service)
        path = REPORTS / (service + ".cdx.json")
        trivy("image", path, "cyclonedx", image["name"])
        root, packages = bom(path)
        props = {p["name"]: p["value"] for p in root["properties"]}
        require(props["aquasecurity:trivy:ImageID"] == image_id and
                props["aquasecurity:trivy:Labels:org.opencontainers.image.revision"] == image["revision"] and
                packages.get(service + "-service") == project["version"] and packages.get("libc6") and
                packages["spring-boot"] == parts["spring-boot"], "Unexpected SBOM for " + service)
        output = REPORTS / (service + "-scan.json")
        trivy("image", output, "json", image["name"])
        report = read(output)
        require(report["Metadata"]["ImageID"] == image_id, "Scanned a different image")
        summary[service] = dict(assess(report, True), image_id=image_id, revision=image["revision"],
                                libc6=packages["libc6"], spring_boot=packages["spring-boot"])
        print(service, summary[service], flush=True)
    return "blocked" if any(summary[key]["blocking"] for key in ("java", *SERVICES)) else "passed"


if __name__ == "__main__":
    self_test()
    if sys.argv[1:] == ["--self-test"]:
        sys.exit(0)
    REPORTS.mkdir(parents=True, exist_ok=True)
    summary = {"status": "incomplete"}
    try:
        summary["status"] = scan(summary)
    finally:
        (REPORTS / "gate.json").write_text(json.dumps(summary, indent=2), encoding="utf-8")
    if summary["status"] != "passed":
        raise SystemExit("Release blocked by fixable critical vulnerabilities")
