"""Recompute M7-F3a from the original five unpacked Verify and Web artifacts."""
import argparse
import ast
import hashlib
import json
from pathlib import Path
import re
import runpy
import subprocess
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
sys.path.insert(0, str(ROOT / "deploy/pc"))
from aux_images import check_bom
from render import ROLES, profile, verify, prerequisites
from scan import assess, read
from identity_image import high_delta
from manifest import WORKLOADS

F2 = runpy.run_path(str(HERE.parent / "m7-f2/recheck.py"))


def audit(run, revision, workflow):
    def gh(*args):
        return subprocess.check_output(["gh", "run", "view", str(run), *args], cwd=ROOT, encoding="utf-8")
    details = json.loads(gh("--json", "headSha,conclusion,workflowName,jobs"))
    assert details["headSha"] == revision and details["conclusion"] == "success"
    assert details["workflowName"] == workflow
    timings = {}
    for job in details["jobs"]:
        assert job["conclusion"] == "success"
        timings[job["name"]] = [job["startedAt"], job["completedAt"]]
    raw = gh("--log")
    assert len(raw) > 10000
    # Use the same patterns as the repository test-output gate, without running its test-discovery code.
    source = (ROOT / "scripts/check_tests.py").read_text()
    assignment, = ast.parse(source[source.index("sensitive ="):source.index("actual =")]).body
    pattern, flag = assignment.value.args
    assert flag.attr == "I"
    sensitive = re.compile(ast.literal_eval(pattern), re.I)
    hits = sum(bool(sensitive.search(line)) for line in raw.splitlines())
    assert not hits, "Sensitive markers in logs"
    plain = re.sub(r"(?:\x1b|\^\[)\[[0-9;]*m", "", raw)
    lines = [line.split("\t")[-1].split(" ", 1)[-1].strip() for line in plain.splitlines()]
    tags = (("pc count ", "Chromium ") if workflow == "Web" else
            ("F2 cursor ", "M7-F", "M7-E", "M7-D", "Ran ", "M5 baseline", "HIGH across all reports"))
    pages, = [json.loads(line[9:]) for line in lines if line.startswith("pc pages {")]
    delivery = ("Business lab", "Manual lab:", "Lab stopped.", "Static files checked", "Tests  ", "Test Files  ",
                "fonts-noto-cjk", "stale-recovery=", "Checked v3.17.3", "PC credentials verified")
    progress = {}
    if workflow == "Verify":
        rows = [line.split() for line in lines if line.startswith("pc lab ")]
        progress = {name: float(seconds) for _, _, name, seconds in rows}
        assert len(rows) == len(progress) and "cleaned" in progress
        assert "pc diagnostic job-identity ['FlywayException']" in lines
    return dict(progress=progress, run=run, lines=len(lines), marker_hits=hits, conclusion=details["conclusion"], jobs=timings, pages=pages,
                counts=[line for line in lines if line.startswith(tags)],
                delivery=[line for line in lines if line.startswith(delivery)])


def check_counts(ci, web):
    F2["check_counts"](ci, web)
    assert "M7-F3a prior 169, new 6, total 175, skipped 0, output markers 0" in ci["counts"]
    assert any(s.startswith("Ran 12 tests") for s in ci["counts"])
    assert "stale-recovery=3 automatic-writes=0 callback-private=9" in web["delivery"]
    assert "PC credentials verified for four roles" in ci["delivery"]
    assert ci["pages"] == web["pages"]


def chart_checks(chart):
    assert chart["helm"].startswith("v3.17.3+") and chart["sample"] and chart["negative"] == 12
    assert chart["before"] == list(prerequisites()) and chart["temporary"] == list(prerequisites(True))
    assert set(chart["releases"]) == set(ROLES)
    names = {v["image"] for v in WORKLOADS.values()} | {"inbox"}
    images = {n: "127.0.0.1:5000/nexamall/" + n + "@sha256:" +
              hashlib.sha256(("sample-" + n).encode()).hexdigest() for n in names}
    for role in ROLES:
        verify(role, chart["releases"][role], profile(role, images))


def delivery(source, revision):
    base = F2["evidence"](source, revision)
    images = source / ("images-" + revision)
    pc = images / "pc"
    chart_checks(read(pc / "rendered.json"))
    lab = read(pc / "lab.json")
    assert lab["status"] == "passed" and lab["revision"] == revision and lab["cleaned"]
    assert lab["previous"] == 15 and lab["crossDbDenied"] == 3 and lab["mailCount"] == 6
    assert lab["versions"] == {name: list(map(str, range(1, n+1)))
                               for name, n in {"identity": 10, "merchant": 11, "trade": 16}.items()}
    assert set(lab["samples"]) == {"ready", "before-restart", "complete"}
    containers = set(WORKLOADS) | {"postgres", "identity-mail", "merchant-mail"}
    for sample in lab["samples"].values():
        assert set(sample["values"]) == containers and sample["at"]
    stages = ("network", "migration-blocked", "migrated", "prepared-twice", "boundaries",
              "stop-trade", "start-trade", "restart", "done", "verified", "cleaned")
    times = [lab["elapsed"][key] for key in stages]
    assert times == sorted(times) and times[-1] > 0
    assert len(lab["images"]) == len(set(lab["images"].values())) == 6
    assert len(lab["pages"]) == 4 and sum(map(len, lab["pages"].values())) == 15
    assert set(lab["pages"]) == set(lab["http"]) == {"buyer", "merchant", "platform", "account"}
    assert all(result["matched"] >= 5 and result["excluded"] >= 3 for result in lab["http"].values())
    assert lab["gatewayBoundary"] == {"/api/buyer/status": 401, "/internal/buyer/status": 404, "/submit": 404, "/deliver": 404}
    assert lab["calls"]["trade"] == {"200": 5} and lab["calls"]["gateway"]["buyer-orders/503"] == 1
    assert lab["calls"]["identity"]["online-check/active"] == 5
    assert lab["calls"]["identity"]["merchant-online-check/active"] > 0
    for name in ("gateway", "merchant"):
        for route in ("apply", "upload", "decision", "invite", "accept", "remove", "change"):
            assert lab["calls"][name][route + "/200"] == 1
        assert lab["calls"][name]["open/200"] == 2 and lab["calls"][name]["change/403"] == 1
    assert lab["calls"]["gateway"]["buyer-orders/200"] == 5
    for key in "firstList firstDetail secondList secondDetail apply approve openA openC invite accept pause remove".split():
        assert lab["browser"][key] == 200
    for k, v in dict(orderReads=6, orderChecks=3, businessWrites=10, unavailable=503, retry=200,
                     staleResume=403, logout=200, platformSession=200, merchantSession=200).items():
        assert lab["browser"][k] == v
    for k, v in dict(purchases=1, total_jpy=19500, shop_1_jpy=12000, shop_2_jpy=7500, lines=3,
                     approvals=1, shops=2, paused_a_v2=1, untouched_c_v1=1, removed_operator=1,
                     retained_reader=1, employee_view_a=1, shop_changes=1, bound_reviewers=1, revoked_buyer=1,
                     active_actions=1, staff_audits=6, employee_pauses=1, shop_audits=1, granted=2, removed=1,
                     invited=1, accepted=1, bindings=1, shop_orders=2, accounts=4, authorized_accounts=4,
                     buyer_logins=2, active_buyer_devices=1, signed_in_accounts=4, refunds=0, work=0, outbox=0).items():
        assert lab["database"][k] == v
    for name in ("identity", "gateway", "merchant"):
        assert lab["images"][name] == base["gate" if name == "merchant" else name]["image"]["id"]
    for name in ("trade", "payment", "inventory", "channel"):
        original = read(images / f"images/{name}.json")
        assert original["revision"] == revision and not original["dirty"]
        assert original["id"] == read(images / f"supply/{name}-scan.json")["Metadata"]["ImageID"]
        if name == "trade":
            assert lab["images"][name] == original["id"]
    extra = {}
    for name in ("pc", "inbox"):
        info = read(pc / (name + ".json"))
        assert info["status"] == "passed" and info["revision"] == revision and info["id"] == lab["images"][name]
        assert info["runtime"] == dict(uid=10001, pid1="java", probe=200 if name == "pc" else 404)
        assert info["scanner"] == base["gate"]["scanner"]
        check_bom(info, name, read(pc / (name + ".cdx.json")))
        scan = read(pc / (name + "-scan.json"))
        assert scan["Metadata"]["ImageID"] == info["id"]
        assert assess(scan, True) == info["gate"] and not info["gate"]["blocking"]
        expected = {f"pages/{area}/{path}": sha for area in ("buyer", "merchant", "platform")
                    for path, sha in lab["pages"][area].items()} if name == "pc" else {}
        assert info["pages"] == expected
        extra[name] = info
    scans = {path.name.removesuffix("-scan.json"): read(path) for folder in (images / "supply", pc)
             for path in folder.glob("*-scan.json")}
    assert set(scans) == {"java", "trade", "channel", "inventory", "payment", "gateway", "merchant",
                          "identity", "pc", "inbox"}
    raw_files = [*sorted(pc.glob("*.json")), *sorted((images / "images").glob("*.json")),
                 images / "image-runtime.json"]
    hashes = {f.relative_to(images).as_posix(): hashlib.sha256(f.read_bytes()).hexdigest() for f in raw_files}
    base.update(lab=lab, auxiliary=extra, all_high=high_delta(scans), pc_files=hashes)
    return base


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("source", type=Path)
    parser.add_argument("--runs", nargs=3, metavar=("REVISION", "VERIFY", "WEB"))
    args = parser.parse_args()
    if args.runs:
        revision, backend, front = args.runs
        ci, web = audit(int(backend), revision, "Verify"), audit(int(front), revision, "Web")
    else:
        archive = read(HERE / "summary.json")
        ci, web, revision = archive["ci"], archive["web_ci"], archive["lab"]["revision"]
    check_counts(ci, web)
    result = delivery(args.source, revision)
    assert ci["pages"] == result["lab"]["pages"] and ci["progress"] == result["lab"]["elapsed"]
    if args.runs:
        out = ROOT / "target" / ("checked-" + revision + ".json")
        out.write_text(json.dumps(dict(ci=ci, web_ci=web, **result), indent=2), encoding="utf-8")
    else:
        for key, value in result.items():
            assert archive[key] == value, key
    print("Verified", revision, "files", len(result["sha256"]), len(result["pc_files"]),
          "combined HIGH", len(result["all_high"]), "browser", result["lab"]["browser"])


if __name__ == "__main__":
    main()
