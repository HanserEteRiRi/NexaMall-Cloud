"""Run one original Compose scenario with no Maven outputs or repository checkout."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

root = Path(__file__).resolve().parents[1]
command = {"m3": ["verify_m3.py"], "m4": ["verify_m4.py"], "single": ["verify_m5.py"],
           "both": ["verify_m5.py", "--early-refund", "--both"]}[sys.argv[1]]
with tempfile.TemporaryDirectory(prefix="nexamall-images-") as directory:
    work = Path(directory)
    (work / "scripts").mkdir()
    (work / "target/images").mkdir(parents=True)
    for pattern in ("compose.m*.yaml", "scripts/verify_m*.py", "target/images/*.json"):
        for source in root.glob(pattern):
            shutil.copyfile(source, work / source.relative_to(root))
    if any(work.rglob("*.jar")):
        raise RuntimeError("Unexpected JAR in isolated project")
    print("Isolated Compose", *command, "host JARs=0", flush=True)
    subprocess.run([sys.executable, work / "scripts" / command[0], *command[1:]], cwd=work, check=True)
