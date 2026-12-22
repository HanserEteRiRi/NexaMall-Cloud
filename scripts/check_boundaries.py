"""Exercise the real parent Enforcer rules in a disposable Maven reactor."""
from pathlib import Path
import os
import subprocess
import tempfile
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parents[1]
wrapper = root / ("mvnw.cmd" if os.name == "nt" else "mvnw")
parent = ET.parse(root / "pom.xml")
version = parent.findtext("{*}version")
modules = parent.find("{*}modules")
ET.register_namespace("", "http://maven.apache.org/POM/4.0.0")
modules.clear()
names = ["inventory-contract", "inventory-service", "trade-service", "identity-service", "gateway-service", "merchant-service"]
for name in names:
    ET.SubElement(modules, "module").text = name

with tempfile.TemporaryDirectory(prefix="nexamall-boundary-") as directory:
    work = Path(directory)
    parent.write(work / "pom.xml", encoding="utf-8")
    for name in names:
        (work / name).mkdir()
    for caller, target in [("trade-service", names[0]), ("trade-service", names[1]),
                           ("trade-service", names[3]), ("identity-service", names[2]),
                           ("gateway-service", names[2]), ("identity-service", names[4]),
                           ("merchant-service", names[3]), ("gateway-service", names[5])]:
        for name in names:
            dependency = f"""<dependencies><dependency>
                <groupId>com.nexamall</groupId><artifactId>{target}</artifactId>
                <version>{version}</version></dependency></dependencies>""" if name == caller else ""
            (work / name / "pom.xml").write_text(f"""<project>
                <modelVersion>4.0.0</modelVersion>
                <parent><groupId>com.nexamall</groupId><artifactId>nexamall</artifactId>
                <version>{version}</version></parent><artifactId>{name}</artifactId>
                {dependency}</project>""", encoding="utf-8")
        result = subprocess.run([str(wrapper), "-B", "-ntp", "-f", str(work / "pom.xml"), "package"],
                                cwd=root, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                encoding="utf-8", errors="replace", timeout=180)
        blocked = target.endswith("-service")
        if (bool(result.returncode) != blocked or
                (blocked and ("BannedDependencies" not in result.stdout or
                              "com.nexamall:" + target not in result.stdout))):
            raise SystemExit(result.stdout)
        print(caller, "->", target, "blocked" if blocked else "allowed")
