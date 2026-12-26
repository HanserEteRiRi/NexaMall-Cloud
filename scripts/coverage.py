"""Merge a single -Pcoverage clean verify run. No production JAR is modified."""
import json
from pathlib import Path
import subprocess
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
TRADE = ROOT / "trade-service/target"
OUTPUT = TRADE / "coverage-report"
OUTPUT.mkdir(exist_ok=True)
PROBES = {
    "merchant": ("MerchantApplication", "main"),
    "gateway": ("GatewayApplication", "main"),
    "identity": ("IdentityHttp", "handle"),
    "trade": ("TradeSaga", "run"),
    "payment": ("PaymentService", "expire"),
    "inventory": ("InventoryService", "reserve"),
    "channel": ("ChannelEndpoint", "apply"),
}


def cli(*args):
    subprocess.run(["java", "-jar", TRADE / "tools/cli.jar", *args], cwd=ROOT, check=True)


def report(service, data, children=False):
    module = ROOT / (service + "-service")
    directory = OUTPUT / service
    directory.mkdir(exist_ok=True)
    xml = directory / ("children.xml" if children else "jacoco.xml")
    html = [] if children else ["--html", directory]
    cli("report", data, "--classfiles", module / "target/classes", "--sourcefiles",
        module / "src/main/java", "--xml", xml, *html)
    return ElementTree.parse(xml).getroot()


def counters(root):
    result = {}
    for counter in root.findall("counter"):
        kind = counter.get("type")
        if kind in ("LINE", "BRANCH"):
            hits = int(counter.get("covered"))
            total = hits + int(counter.get("missed"))
            result[kind] = [hits, total]
    return result


def merge(name, files):
    if not files:
        raise SystemExit("No coverage for " + name)
    destination = OUTPUT / (name + ".exec")
    cli("merge", *files, "--destfile", destination)
    return destination


outputs = sorted(ROOT.glob("*/target/coverage/*.exec"))
files = [f for f in outputs if f.stat().st_size]
missing = [f.name for f in outputs if not f.stat().st_size and f.with_name(f.stem + "-snapshot.exec") not in files]
print(f"Empty outputs without a pre-exit snapshot: {missing}", flush=True)
summary_file = OUTPUT / "summary.json"
if not any(f.name.startswith("unit-") for f in files) or not any(f.name.startswith("it-") for f in files):
    raise SystemExit("Both Surefire and Failsafe coverage required")
merged = merge("all", files)
summary = {}
for service, (owner, method) in PROBES.items():
    own = [f for f in files if f.name.startswith(service + "-")]
    child = report(service, merge(service, own), children=True)
    path = f"package/class[@name='com/nexamall/{service}/{owner}']/method[@name='{method}']"
    hits = sum(counters(m)["LINE"][0] for m in child.findall(path))
    if not hits:
        raise SystemExit(f"Missing child process probe for {owner}.{method}")
    if service == "merchant":
        for owner_class, function in (("MerchantHttp", "dispatch"), ("MerchantOnline", "check"),
                                      ("Reviews", "decide"), ("ShopOperations", "change"),
                                      ("Invitations", "issue"), ("Acceptance", "accept"),
                                      ("StaffRights", "authorizeChange"), ("StaffChanges", "change"),
                                      ("StaffRoles", "append")):
            probe = f"package/class[@name='com/nexamall/merchant/{owner_class}']/method[@name='{function}']"
            if not sum(counters(m)["LINE"][0] for m in child.findall(probe)):
                raise SystemExit("Missing merchant process coverage for " + function)
    if service == "gateway":
        for owner_class, function in (("GatewayApplication", "ingress"), ("Transport", "internalClient"),
                                      ("Buckets", "take")):
            probe = f"package/class[@name='com/nexamall/gateway/{owner_class}']/method[@name='{function}']"
            if not sum(counters(m)["LINE"][0] for m in child.findall(probe)):
                raise SystemExit("Missing gateway process coverage for " + function)
    summary[service] = dict(counters(report(service, merged)), child_method=f"{owner}.{method}",
                            child_lines=hits, snapshots=sum(f.name.endswith("-snapshot.exec") for f in own))
    print(service, summary[service], flush=True)
summary["missing"] = missing
summary_file.write_text(json.dumps(summary, indent=2), encoding="utf-8")
