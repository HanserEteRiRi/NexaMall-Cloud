"""Build local-only images. --measure uses empty per-service Maven caches, then repeats."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import secrets
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
SERVICES = ("inventory", "trade", "payment", "channel")
OUTPUT = ROOT / "target/images"


def run(*args):
    return subprocess.check_output(args, cwd=ROOT, encoding="utf-8").strip()


def build(service):
    name = f"nexamall/{service}:{revision}"
    command = ["docker", "build", "--progress=plain", "--build-arg", "SERVICE=" + service,
               "--build-arg", "REVISION=" + revision, "-t", name]
    if args.measure:
        command.extend(["--build-arg", "CACHE_ID=nm-" + secrets.token_hex(10)])
    data = dict(name=name, revision=revision, dirty=dirty, bases=bases)
    for mode in (["cold", "warm"] if args.measure else ["build"]):
        start = time.monotonic()
        log = OUTPUT / f"{service}-{mode}.log"
        with log.open("w") as stream:
            result = subprocess.run(command + (["--no-cache"] if mode == "cold" else []) + ["."],
                                    cwd=ROOT, stdout=stream, stderr=subprocess.STDOUT,
                                    env=dict(os.environ, DOCKER_BUILDKIT="1"))
        if result.returncode:
            raise RuntimeError(log.read_text(encoding="utf-8", errors="replace")[-2300:])
        data[mode + "_seconds"] = round(time.monotonic() - start, 2)
        image = json.loads(run("docker", "image", "inspect", name))[0]
        if image["Config"]["User"] != "10001:10001" or image["Config"]["Labels"]["org.opencontainers.image.revision"] != revision:
            raise RuntimeError("Unexpected image configuration for " + name)
        if mode == "warm" and data["id"] != image["Id"]:
            raise RuntimeError("Warm build changed " + name)
        data.update(id=image["Id"], size_bytes=image["Size"], platform=image["Os"] + "/" + image["Architecture"],
                    repo_digests=image.get("RepoDigests") or [])
    check = """set -eu
    test "$(id -u)" = 10001
    test -w /tmp && test ! -w /app.jar
    for tool in mvn javac git; do if command -v "$tool"; then exit 1; fi; done
    test ! -e /source
    test ! -e /root/.m2
    test -z "$(find /app -type f ! -name '*.jar')"
    test -z "$(find /app -iname '*jacoco*' -o -iname '*junit*' -o -iname '*archunit*')"
    du -sb /app/lib /app.jar
    """
    data["app_bytes"] = run("docker", "run", "--rm", "--entrypoint", "sh", name, "-c", check)
    (OUTPUT / (service + ".json")).write_text(json.dumps(data, indent=2), encoding="utf-8")
    print(service, data, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--measure", action="store_true")
    parser.add_argument("--service", choices=SERVICES)
    parser.add_argument("--jobs", type=int, default=1)
    args = parser.parse_args()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    revision = run("git", "rev-parse", "HEAD")
    dirty = bool(run("git", "status", "--porcelain"))
    bases = [line.split()[1] for line in (ROOT / "Dockerfile").read_text().splitlines() if line.startswith("FROM ")]
    with ThreadPoolExecutor(max_workers=args.jobs) as pool:
        list(pool.map(build, [args.service] if args.service else SERVICES))
