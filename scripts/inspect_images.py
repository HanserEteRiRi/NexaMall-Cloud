"""Check the exported runtime filesystems without running any image as root."""
import io
import json
from pathlib import Path
import subprocess
import tarfile
import zipfile

from build_images import OUTPUT, SERVICES, run

for service in SERVICES:
    metadata = json.loads((OUTPUT / (service + ".json")).read_text(encoding="utf-8"))
    cid = run("docker", "create", metadata["id"])
    checked = []
    try:
        with subprocess.Popen(["docker", "export", cid], stdout=subprocess.PIPE) as process:
            with tarfile.open(fileobj=process.stdout, mode="r|", bufsize=1024 * 1024) as archive:
                for item in archive:
                    if not item.isfile():
                        continue
                    path = Path(item.name)
                    if (path.name in ("mvn", "mvnw", "javac", "id_rsa", "id_ed25519", ".env") or
                            path.suffix in (".java", ".key", ".p12") or item.name.startswith(("source/", "root/.m2/"))):
                        raise RuntimeError(item.name)
                    if path.suffix == ".pem" and b"PRIVATE KEY" in archive.extractfile(item).read():
                        raise RuntimeError(item.name)
                    if item.name == "app.jar" or (item.name.startswith("app/lib/") and "-contract-" in item.name):
                        with zipfile.ZipFile(io.BytesIO(archive.extractfile(item).read())) as jar:
                            if service == "trade" and item.name == "app.jar":
                                provider = jar.read("META-INF/services/io.grpc.NameResolverProvider")
                                if provider.strip() != b"com.nexamall.trade.InventoryDns":
                                    raise RuntimeError("Inventory DNS provider missing from trade runtime")
                            for member in jar.namelist():
                                if member.endswith((".proto", ".java", "Test.class", ".key", ".pem", ".exec")) or "application-test" in member:
                                    raise RuntimeError(member)
                        checked.append(path.name)
            process.stdout.read()
            if process.wait() or "app.jar" not in checked or len(checked) < 2:
                raise RuntimeError("Incomplete image inspection")
        print(service, metadata["id"], checked)
    finally:
        run("docker", "rm", cid)
