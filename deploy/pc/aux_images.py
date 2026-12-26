"""Build and verify the two JDK-only PC workloads after the seven service gates."""
from datetime import datetime, timezone
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import tempfile
from xml.etree import ElementTree
import zipfile

import pages

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "scripts"))
from scan import REPORTS, ROOT, SERVICES, assess, read, require, run, trivy
from identity_image import wait_for

OUT = ROOT / "target/pc"
DOCKERFILE = HERE / "Auxiliary.Dockerfile"
MAIN = {"pc": "PcServer", "inbox": "Inbox"}
AREAS = ("buyer", "merchant", "platform")


def bases():
    def refs(path):
        return [line.split()[1] for line in path.read_text(encoding="utf-8").splitlines()
                if line.startswith("FROM ")]
    expected = refs(ROOT / "Dockerfile")
    require(len(expected) == 2 and refs(DOCKERFILE) == expected and
            all(re.fullmatch(r".+@sha256:[a-f0-9]{64}", b) for b in expected), "Unexpected base images")
    return expected


def stage(role, directory, root=ROOT):
    source = MAIN[role] + ".java"
    (directory / source).write_bytes((HERE / "runtime" / source).read_bytes())
    expected = {}
    for area in AREAS if role == "pc" else ():
        for name, data in pages.files(area, root).items():
            key = f"pages/{area}/{name}"
            path = directory / key
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
            expected[key] = pages.digest(data)
    return expected


def build(role, revision, version):
    name = f"nexamall/{role}:{revision}"
    pinned = bases()
    with tempfile.TemporaryDirectory() as tmp:
        expected = stage(role, Path(tmp))
        subprocess.run(["docker", "build", "--network=none", "-f", DOCKERFILE,
                        "--build-arg", "ROLE=" + role, "--build-arg", "MAIN=" + MAIN[role],
                        "--build-arg", "REVISION=" + revision, "--build-arg", "VERSION=" + version,
                        "-t", name, tmp], cwd=ROOT, check=True)
    image = json.loads(run("docker", "image", "inspect", name))[0]
    config = image["Config"]
    require(config["User"] == "10001:10001" and config["Entrypoint"] == ["java", "-jar", "/app.jar"]
            and not config.get("Cmd") and config["Labels"]["org.opencontainers.image.title"] == role
            and config["Labels"]["org.opencontainers.image.revision"] == revision, "Wrong build for " + role)
    return dict(name=name, revision=revision, size_bytes=image["Size"], id=image["Id"],
                pages=expected, bases=pinned, version=version)


def check_jar(data, role, version):
    main = MAIN[role]
    meta = "META-INF/maven/com.nexamall/" + role + "/pom."
    expected = {"META-INF/MANIFEST.MF", meta + "properties", meta + "xml", main + ".class"}
    if role == "pc":
        expected.add("PcServer$Asset.class")
    with zipfile.ZipFile(io.BytesIO(data)) as jar:
        require(sorted(i.filename for i in jar.infolist() if not i.is_dir()) == sorted(expected)
                and "Main-Class: " + main in jar.read("META-INF/MANIFEST.MF").decode().splitlines(),
                "Unexpected application contents")
        props = dict(line.split("=", 1) for line in jar.read(meta + "properties").decode().splitlines())
        pom = ElementTree.fromstring(jar.read(meta + "xml"))
        require(props == dict(groupId="com.nexamall", artifactId=role, version=version)
                and all(pom.findtext("{*}" + k) == v for k, v in props.items()), "Invalid Maven coordinates")


def inspect_runtime(image, role):
    cid = run("docker", "create", image["id"])
    try:
        found = {}
        jar = None
        with subprocess.Popen(["docker", "export", cid], stdout=subprocess.PIPE) as process:
            with tarfile.open(fileobj=process.stdout, mode="r|", bufsize=1024 * 1024) as archive:
                for item in archive:
                    if item.isdir():
                        continue
                    path = Path(item.name)
                    if item.name == "app.jar" or item.name.startswith("pages/"):
                        require(item.isfile() and item.uid == 0 and not item.mode & 0o022, "Unsafe runtime file")
                        data = archive.extractfile(item).read()
                        if item.name == "app.jar":
                            check_jar(data, role, image["version"])
                            jar = pages.digest(data)
                        else:
                            found[item.name] = pages.digest(data)
                    elif item.isfile():
                        require(path.name not in ("mvn", "mvnw", "javac", "git", "id_rsa", "id_ed25519", ".env")
                                and path.suffix not in (".java", ".key", ".p12")
                                and not item.name.startswith(("source/", "root/.m2/"))
                                and (path.suffix != ".pem" or b"PRIVATE KEY" not in archive.extractfile(item).read()),
                                "Unexpected build or private file")
            process.stdout.read()
            require(process.wait() == 0 and jar and found == image["pages"], "Runtime digest mismatch")
        return jar
    finally:
        run("docker", "rm", "-v", cid)


def smoke(role, image_id):
    flags = ("-e", "PC_AREA=buyer") if role == "pc" else ("--tmpfs", "/inbox:uid=10001,gid=10001,mode=0700")
    port, status = (9101, 200) if role == "pc" else (9600, 404)
    cid = run("docker", "run", "-d", "--network=none", *flags, image_id)
    try:
        wait_for(cid, "bash", "-ec", rf"""exec 3<>/dev/tcp/127.0.0.1/{port}
            printf 'GET / HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n' >&3
            read -r proto status text <&3
            test "$status" = {status}""")
        runtime = json.loads(run("docker", "inspect", cid))[0]
        processes = run("docker", "top", cid, "-eo", "pid,uid,comm").splitlines()
        require(runtime["Image"] == image_id and
                [str(runtime["State"]["Pid"]), "10001", "java"] in [p.split() for p in processes],
                "Unexpected auxiliary runtime")
        return dict(uid=10001, pid1="java", probe=status)
    finally:
        run("docker", "rm", "-fv", cid)


def check_bom(image, role, document):
    props = {p["name"]: p["value"] for p in document["metadata"]["component"]["properties"]}
    parts = document["components"]
    require(document["bomFormat"] == "CycloneDX" and props["aquasecurity:trivy:ImageID"] == image["id"]
            and props["aquasecurity:trivy:Labels:org.opencontainers.image.revision"] == image["revision"]
            and any(c["name"] == "libc6" and c.get("version") for c in parts)
            and any(c["name"] == role and c.get("version") == image["version"]
                    and c.get("group") == "com.nexamall"
                    and any(p["name"] == "aquasecurity:trivy:FilePath" and p["value"] == "app.jar"
                            for p in c.get("properties", ())) for c in parts), "Unexpected SBOM for " + role)


def check_scanner(gate):
    scanner = json.loads(run("trivy", "version", "--format", "json"))
    for db in ("VulnerabilityDB", "JavaDB"):
        require(scanner[db] == gate["scanner"][db] and
                datetime.fromisoformat(scanner[db]["NextUpdate"].replace("Z", "+00:00")) >
                datetime.now(timezone.utc), "Changed or expired " + db)
    return scanner


def main():
    revision = run("git", "rev-parse", "HEAD")
    require(not run("git", "status", "--porcelain"), "Clean checkout required")
    gate = read(REPORTS / "merchant-gate.json")
    require(gate["status"] == "passed" and gate["image"]["revision"] == revision, "Merchant gate required")
    for service in (*SERVICES, "identity", "gateway", "merchant"):
        prior = read(REPORTS / (service + "-gate.json")) if service not in SERVICES else None
        image = prior["image"] if prior else read(ROOT / f"target/images/{service}.json")
        require(image["revision"] == revision and not image.get("dirty") and not gate[service]["blocking"]
                and run("docker", "image", "inspect", "--format", "{{.Id}}", image["name"]) == image["id"]
                and read(REPORTS / (service + "-scan.json"))["Metadata"]["ImageID"] == image["id"],
                "Unverified prerequisite: " + service)
    version = read(REPORTS / "java.json")["metadata"]["component"]["version"]
    require(version == ElementTree.parse(ROOT / "pom.xml").findtext("{*}version"), "Wrong project version")
    OUT.mkdir(parents=True, exist_ok=True)
    for role in MAIN:
        image = build(role, revision, version)
        image["jar_sha256"] = inspect_runtime(image, role)
        image["runtime"] = smoke(role, image["id"])
        image["scanner"] = check_scanner(gate)
        cdx, output = OUT / (role + ".cdx.json"), OUT / (role + "-scan.json")
        trivy("image", cdx, "cyclonedx", image["name"])
        check_bom(image, role, read(cdx))
        trivy("image", output, "json", image["name"])
        report = read(output)
        require(report["Metadata"]["ImageID"] == image["id"], "Scanned a different image")
        image["gate"] = assess(report, True)
        image["status"] = "blocked" if image["gate"]["blocking"] else "passed"
        (OUT / (role + ".json")).write_text(json.dumps(image, indent=2), encoding="utf-8")
        print(role, image["id"], image["runtime"], image["gate"], flush=True)
        require(image["status"] == "passed", "Fixable critical vulnerability in " + role)


def self_test():
    bases()
    with tempfile.TemporaryDirectory() as tmp:
        root = Path(tmp)
        for area in AREAS:
            dist = root / f"web/apps/{area}-pc/dist"
            (dist / "assets").mkdir(parents=True)
            (dist / ".gateway-origin").write_bytes(pages.GATEWAY.encode())
            (dist / "index.html").write_bytes(b'<script src="/assets/demo-abcdefgh.js"></script>')
            (dist / "assets/demo-abcdefgh.js").write_bytes(area.encode())
        for role, main_class in MAIN.items():
            folder = root / role
            folder.mkdir()
            expected = stage(role, folder, root)
            actual = {p.relative_to(folder).as_posix() for p in folder.rglob("*") if p.is_file()}
            require(actual == {*expected, main_class + ".java"} and len(expected) == (9 if role == "pc" else 0),
                    "Invalid build context")
    image = dict(id="sample", revision="abc", version="1")
    props = [{"name": "aquasecurity:trivy:" + k, "value": v} for k, v in
             [("ImageID", "sample"), ("Labels:org.opencontainers.image.revision", "abc")]]
    document = dict(bomFormat="CycloneDX", metadata=dict(component=dict(properties=props)),
                    components=[dict(name="libc6", version="1"), dict(name="pc", version="1", group="com.nexamall",
                                properties=[dict(name="aquasecurity:trivy:FilePath", value="app.jar")])])
    check_bom(image, "pc", document)
    for wrong_image, role in [(dict(image, id="other"), "pc"), (image, "inbox"), (dict(image, version="2"), "pc")]:
        try:
            check_bom(wrong_image, role, document)
        except ValueError:
            continue
        raise AssertionError("Accepted an unrelated image SBOM")
    print("Auxiliary bases, build contexts and SBOM checks passed offline")


if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]:
        self_test()
    elif len(sys.argv) == 1:
        main()
    else:
        raise SystemExit("usage: aux_images.py [--self-test]")
