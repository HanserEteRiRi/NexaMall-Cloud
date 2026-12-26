"""Render unprivileged, independent releases. The example digests are non-installable placeholders."""
import argparse
from copy import deepcopy
import hashlib
import json
from pathlib import Path
import re
import subprocess

import yaml

from database import job, require
from manifest import NAMESPACE, WORKLOADS, validate
from network import MIGRATIONS, check_network, prerequisites

HERE = Path(__file__).resolve().parent
ROLES = (*WORKLOADS, *MIGRATIONS)
IMAGES = {profile["image"] for profile in WORKLOADS.values()} | {"inbox"}
LABEL = "app.kubernetes.io/name"


def profile(name, images):
    if name in WORKLOADS:
        spec = WORKLOADS[name]
        params = {key: deepcopy(spec[key]) for key in ("env", "ports", "cpu", "memory")}
        params.update(role=name, image=images[spec["image"]])
        if name in ("merchant", "identity"):
            params["inboxImage"] = images["inbox"]
        return params
    db = name.removesuffix("-migrate")
    return dict(role=name, image=images[db], ports=[], cpu=1000, memory=512, env=job(db, "migrate"))


def render(name, values, lint=True):
    options = [str(HERE / "chart"), "-n", NAMESPACE, "-f", "-"]
    def call(args):
        return subprocess.run(["helm", *args, *options], check=True, text=True,
                              input=json.dumps(values), capture_output=True, timeout=30).stdout
    if lint:
        call(["lint", "--strict"])
    return list(yaml.safe_load_all(call(["template", name])))


def verify(name, docs, expected):
    batch = name in MIGRATIONS
    tls = not batch and not name.endswith("-pc")
    kinds = {"ServiceAccount", "NetworkPolicy"} | ({"Job"} if batch else {"Deployment", "Service"})
    resources = {doc["kind"]: doc for doc in docs}
    require(resources.keys() == kinds and len(docs) == len(kinds), "Unexpected resources")
    for item in docs:
        require(item["metadata"]["namespace"] == NAMESPACE and item["metadata"]["name"] == name, "Wrong target")
    check_network(name, docs)
    require(resources["ServiceAccount"]["automountServiceAccountToken"] is False, "Token mount")
    workload = resources["Job" if batch else "Deployment"]["spec"]
    if batch:
        require(workload["backoffLimit"] == 0 and workload["activeDeadlineSeconds"] == 300, "Unbounded migration")
    else:
        service = resources["Service"]["spec"]
        require(service["type"] == "ClusterIP" and service.keys() == {"type", "selector", "ports"}
                and service["selector"] == workload["selector"]["matchLabels"] == {LABEL: name}
                and [(p["protocol"], p["port"], p["targetPort"]) for p in service["ports"]]
                == [("TCP", p, p) for p in expected["ports"]], "Service mismatch")
    pod = workload["template"]["spec"]
    require(workload["template"]["metadata"]["labels"] == {LABEL: name}
            and pod["serviceAccountName"] == name and pod["automountServiceAccountToken"] is False
            and pod["enableServiceLinks"] is False and pod["terminationGracePeriodSeconds"] == 40
            and pod["restartPolicy"] == ("Never" if batch else "Always")
            and pod["securityContext"] == dict(runAsNonRoot=True, runAsUser=10001, runAsGroup=10001,
                                               fsGroup=10001, seccompProfile={"type": "RuntimeDefault"})
            and not set(pod).intersection(("initContainers", "ephemeralContainers", "hostNetwork",
                                          "hostPID", "hostIPC", "hostAliases")), "Pod boundary")
    images = {name: expected["image"]}
    mounts = [{"name": "tmp", "mountPath": "/tmp"}]
    volumes = [{"name": "tmp", "emptyDir": {"sizeLimit": "64Mi"}}]
    keys = ["SPRING_DATASOURCE_PASSWORD"] if "SPRING_DATASOURCE_USERNAME" in expected["env"] else []
    if tls:
        mounts.append(dict(name="tls", mountPath="/run/tls", readOnly=True))
        volumes.append(dict(name="tls", secret=dict(secretName=name + "-tls", defaultMode=0o440)))
        keys.extend(["IDENTITY_SIGNING_KEY", "IDENTITY_WRAP_KEY"] if name == "identity" else ["IDENTITY_PUBLIC_KEY"])
    if "inboxImage" in expected:
        images["inbox"] = expected["inboxImage"]
        volumes.append(dict(name="inbox", emptyDir=dict(medium="Memory", sizeLimit="4Mi")))
    require(pod["volumes"] == volumes and [c["name"] for c in pod["containers"]] == list(images), "Unexpected volume or container")
    env = [dict(name=k, value=v) for k, v in sorted(expected["env"].items())]
    env += [dict(name=k, valueFrom=dict(secretKeyRef=dict(name=name + "-runtime", key=k))) for k in keys]
    for c in pod["containers"]:
        main = c["name"] == name
        cpu, mem = (expected["cpu"], expected["memory"]) if main else (250, 128)
        require(c["image"] == images[c["name"]] and not set(c).intersection(("envFrom", "command", "args", "lifecycle"))
                and c["securityContext"] == dict(readOnlyRootFilesystem=True, allowPrivilegeEscalation=False,
                                                  capabilities={"drop": ["ALL"]})
                and c["resources"]["limits"] == dict(cpu=f"{cpu}m", memory=f"{mem}Mi")
                and c.get("env", []) == (env if main else [])
                and c["volumeMounts"] == (mounts if main else [dict(name="inbox", mountPath="/inbox")])
                and c.get("ports", []) == [dict(name=f"tcp-{p}", containerPort=p, protocol="TCP")
                                            for p in (expected["ports"] if main else [])], "Container mismatch")
        if not batch:
            ports = " ".join(map(str, expected["ports"])) if main else "9600"
            for probe in ("startupProbe", "livenessProbe", "readinessProbe"):
                require(c[probe]["exec"]["command"] == ["/bin/bash", "-ec",
                        f"for port in {ports}; do : >/dev/tcp/127.0.0.1/$port; done"], "Wrong listener probe")

def validate_images(images):
    require(images.keys() == IMAGES and len(set(images.values())) == len(IMAGES), "Image inventory")
    digests = set()
    for key, ref in images.items():
        require(re.fullmatch(r"127[.]0[.]0[.]1:5000/nexamall/" + key + r"@sha256:[a-f0-9]{64}", ref), "Wrong reference")
        digests.add(ref.split("@")[1])
    require(len(digests) == len(IMAGES), "Reused image digest")


def negative(images, results):
    # Template validation and independent rendered-resource validation are separate gates.
    for role, patch in [
        ("trade", {"image": images["merchant"]}),
        ("identity", {"ports": [9081]}),
        ("merchant", {"inboxImage": images["inbox"].split("@")[0] + ":latest"}),
        ("trade-migrate", {"env": WORKLOADS["trade"]["env"]}),
        ("buyer-pc", {"env": WORKLOADS["merchant-pc"]["env"]}),
    ]:
        try:
            render(role, {**profile(role, images), **patch}, False)
        except subprocess.CalledProcessError:
            continue
        raise ValueError("Bad values rendered")
    for key in ("extra", "policy", "secret", "sidecar", "mount", "privileged", "port"):
        docs = deepcopy(results["identity"])
        resources = {obj["kind"]: obj for obj in docs}
        pod = resources["Deployment"]["spec"]["template"]["spec"]
        app, inbox = pod["containers"]
        if key == "extra":
            pod["initContainers"] = [deepcopy(inbox)]
        elif key == "policy":
            resources["NetworkPolicy"]["spec"]["ingress"] = [{}]
        elif key == "secret":
            app["env"][-1]["valueFrom"]["secretKeyRef"]["name"] = "unrelated"
        elif key == "sidecar":
            inbox["image"] = images["pc"]
        elif key == "mount":
            inbox["volumeMounts"] += app["volumeMounts"]
        elif key == "privileged":
            app["securityContext"]["privileged"] = True
        else:
            app["ports"][0]["hostPort"] = 9081
        try:
            verify("identity", docs, profile("identity", images))
        except (ValueError, RuntimeError):
            continue
        raise ValueError("Unsafe rendered resource")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--images", type=Path, help="JSON map of six pinned local OCI references")
    args = parser.parse_args()
    version = subprocess.check_output(["helm", "version", "--short"], text=True).strip()
    require(version.split("+")[0] == "v3.17.3", "Expected Helm v3.17.3")
    validate()
    images = json.loads(args.images.read_text()) if args.images else {
        name: "127.0.0.1:5000/nexamall/" + name + "@sha256:" + hashlib.sha256(("sample-" + name).encode()).hexdigest()
        for name in IMAGES}
    validate_images(images)
    results = {}
    for name in ROLES:
        params = profile(name, images)
        results[name] = render(name, params)
        verify(name, results[name], params)
    negative(images, results)
    out = HERE.parents[1] / "target/pc"
    out.mkdir(parents=True, exist_ok=True)
    report = dict(helm=version, sample=not args.images, releases=results, before=list(prerequisites()),
                  temporary=list(prerequisites(True)), negative=12)
    (out / "rendered.json").write_text(json.dumps(report, sort_keys=True, indent=2), encoding="utf-8")
    print("Checked", version, "10 releases, 12 containers, 12 rejections, sample =", not args.images)


if __name__ == "__main__":
    main()
