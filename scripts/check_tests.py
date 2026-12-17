"""Run after a full clean verify. Compare test identities including parameter indices."""
from pathlib import Path
from xml.etree import ElementTree

root = Path(__file__).resolve().parents[1]
expected = set((root / "scripts/m5-tests.txt").read_text(encoding="utf-8").splitlines())
if len(expected) != 62:
    raise SystemExit("Expected 62 distinct M5 cases")
actual = set()
for report in root.glob("*/target/*-reports/TEST-*.xml"):
    for case in ElementTree.parse(report).iter("testcase"):
        identity = case.attrib["classname"] + "#" + case.attrib["name"]
        if identity in actual or any(case.find(tag) is not None for tag in ("skipped", "failure", "error")):
            raise SystemExit("Repeated or unsuccessful case: " + identity)
        actual.add(identity)
missing = expected - actual
if missing:
    raise SystemExit("Missing M5 cases: " + ", ".join(sorted(missing)))
print(f"M5 baseline {len(expected)}/{len(expected)}, additional tests {len(actual - expected)}")
for name in sorted(actual - expected):
    print("+", name)
