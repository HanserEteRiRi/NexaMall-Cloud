"""Run only on a disposable GitHub Linux runner, using the already inspected local images."""
from collections import Counter
from contextlib import ExitStack, contextmanager
from datetime import datetime, timezone
import http.client
import json
import os
from pathlib import Path
import queue
import re
import secrets
import select
import shutil
import signal
import socket
import socketserver
import subprocess
import threading
import time

from database import Databases, VERSIONS, require
from keys import Keys
from manifest import WORKLOADS, dns, validate
from pages import ROOT, inventory, verify_http
from proof import Proof

OUT = ROOT / "target/pc"
LIMIT = ("--cap-drop=ALL", "--security-opt=no-new-privileges", "--pids-limit=192")
JVM = "-XX:ActiveProcessorCount=2 -Xmx224m -XX:MaxDirectMemorySize=64m -Xss512k"
PORTS = {"identity": 9081, "gateway": 9080, "buyer-pc": 9101, "merchant-pc": 9102, "platform-pc": 9103}


def docker(*args, data=None, env=None, timeout=70, expect=0):
    # Arguments never include credentials or request bodies. Do not forward daemon diagnostics.
    p = subprocess.run(["docker", *args], capture_output=True, timeout=timeout, input=data,
                       env={**os.environ, **(env or {})})
    if p.returncode != expect:
        raise RuntimeError("Docker " + args[0] + " failed: " + str(p.returncode))
    return p.stdout.decode().strip()


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def verified(revision):
    images = {}
    for name in ("identity", "gateway", "merchant", "trade", "pc", "inbox"):
        supply = ROOT / "target/supply"
        if name in ("pc", "inbox"):
            entry = read(OUT / (name + ".json"))
            require(entry["status"] == "passed" and not entry["gate"]["blocking"], name)
            folder = OUT
        else:
            entry = (read(ROOT / "target/images/trade.json") if name == "trade"
                     else read(supply / (name + "-gate.json"))["image"])
            folder = supply
        actual = docker("image", "inspect", "-f", "{{.Id}}", entry["name"])
        require(actual == entry["id"] == read(folder / (name + "-scan.json"))["Metadata"]["ImageID"]
                and entry["revision"] == revision, "Source or image changed: " + name)
        images[name] = actual
    return images


class Bridge(socketserver.BaseRequestHandler):
    """Byte forwarding only. No HTTP parsing, stored requests or proxying between services."""
    def handle(self):
        try:
            with socket.create_connection(self.server.target, 3) as upstream:
                peers = {self.request: upstream, upstream: self.request}
                while peers:
                    ready, _, _ = select.select(list(peers), [], [], 65)
                    if not ready:
                        return
                    for src in ready:
                        chunk = src.recv(65536)
                        if not chunk:
                            peers.pop(src).shutdown(socket.SHUT_WR)
                        else:
                            peers[src].sendall(chunk)
        except OSError:
            pass


class Forward(socketserver.ThreadingTCPServer):
    daemon_threads = True
    allow_reuse_address = True
    request_queue_size = 64


@contextmanager
def browser_port(host, port):
    # Docker's --internal bridge gives the runner a private interface. Never expose a host port on the LAN.
    require(port in PORTS.values(), "Not a browser listener")
    with Forward(("127.0.0.1", port), Bridge) as server:
        server.target = (host, port)
        thread = threading.Thread(target=server.serve_forever, args=(0.1,), daemon=True)
        thread.start()
        try:
            yield
        finally:
            server.shutdown()
            thread.join(2)


def preflight():
    require(os.environ.get("GITHUB_REPOSITORY", "").lower() == "hansereteriri/nexamall-cloud"
            and os.environ.get("RUNNER_OS") == "Linux" and os.environ.get("PC_RUNNER_KIND") == "github-hosted",
            "Use the original GitHub-hosted Linux runner")
    validate()
    for port in PORTS.values():
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", port))
    mem = {line.split(":")[0]: int(line.split()[1]) // 1024
           for line in Path("/proc/meminfo").read_text().splitlines() if line.startswith(("MemTotal:", "MemAvailable:"))}
    mem.update(cpu=os.cpu_count(), freeDiskMiB=shutil.disk_usage(ROOT).free // 2**20)
    require(mem["MemAvailable"] >= 4096 and mem["freeDiskMiB"] >= 2048, "Insufficient runner resources")
    return mem


class Lab:
    def __init__(self, report):
        self.report = report
        self.images = verified(report["revision"])
        report["images"] = self.images
        self.name = "nm-pc-" + secrets.token_hex(8)
        self.label = "nexamall.pc=" + self.name
        self.keys = Keys()
        self.ids = {}
        self.containers = []
        self.ports = ExitStack()
        self.db = Databases(self.sql, self.job)
        self.root_password = secrets.token_hex(24)
        self.epoch = time.monotonic()

    def mark(self, step):
        elapsed = round(time.monotonic() - self.epoch, 2)
        self.report["elapsed"][step] = elapsed
        print("pc lab", step, elapsed, flush=True)

    def create(self, name, image, env, *flags, share=None, alias=None, cmd=()):
        network = "container:" + self.ids[share] if share else self.name
        options = ["--network", network, "--label", self.label]
        if alias:
            options.extend(["--network-alias", dns(alias)])
        for key in env:
            options.extend(["-e", key])
        cid = docker("create", "--pull=never", *options, *flags, image, *cmd, env=env)
        require(re.fullmatch("[0-9a-f]{64}", cid), "Invalid container ID")
        self.containers.append(cid)
        self.ids[name] = cid
        return cid

    def start(self, name):
        cid = self.ids[name]
        docker("start", cid)
        if name == "postgres":
            command = ("pg_isready", "-h", "127.0.0.1", "-U", "postgres")
        else:
            ports = [9600] if name.endswith("-mail") else WORKLOADS[name]["ports"]
            command = ("bash", "-ec", "for p in " + " ".join(map(str, ports)) +
                       "; do : >/dev/tcp/127.0.0.1/$p; done")
        for _ in range(70):
            if subprocess.run(["docker", "exec", cid, *command], capture_output=True, timeout=6).returncode == 0:
                break
            if docker("inspect", "-f", "{{.State.Running}}", cid) != "true":
                self.diagnostic(name)
                raise RuntimeError("Exited: " + name)
            time.sleep(1)
        else:
            raise TimeoutError("Listener: " + name)
        if name != "postgres":
            pid = docker("inspect", "-f", "{{.State.Pid}}", cid)
            require([pid, "10001", "java"] in [row.split() for row in
                    docker("top", cid, "-eo", "pid,uid,comm").splitlines()], "Unexpected user " + name)
        self.mark("up-" + name + "-" + str(len(self.report["elapsed"])))

    def diagnostic(self, name):
        output = subprocess.run(["docker", "logs", "--tail", "120", self.ids[name]], capture_output=True)
        classes = re.findall(rb"\b[A-Za-z]{2,50}(?:Exception|Error)\b", output.stdout + output.stderr)
        print("pc diagnostic", name, sorted({s.decode("ascii") for s in classes})[:12], flush=True)

    def sql(self, db, text, user="postgres"):
        env = {"PGPASSWORD": self.root_password if user == "postgres" else self.db.passwords[user]}
        return docker("exec", "-i", "-e", "PGPASSWORD", self.ids["postgres"], "psql", "-XAtq", "-v",
                      "ON_ERROR_STOP=1", "-h", "127.0.0.1", "-U", user, "-d", db,
                      data=text.encode(), env=env)

    def job(self, db, env):
        share = "identity-mail" if "PC_REVIEWER_ID" in env else None
        name = "job-" + db
        cid = self.create(name, self.images[db], dict(env, JAVA_TOOL_OPTIONS=JVM), *LIMIT, "--memory=512m",
                          "--cpus=1", share=share)
        docker("start", cid)
        if docker("wait", cid, timeout=110) != "0":
            self.diagnostic(name)
            docker("rm", "-v", cid)
            self.containers.remove(cid)
            raise RuntimeError("Job failed: " + db)
        docker("rm", "-v", cid)
        self.containers.remove(cid)

    def inbox(self, role):
        name = role + "-mail"
        self.create(name, self.images["inbox"], {"JAVA_TOOL_OPTIONS": "-XX:ActiveProcessorCount=1 -Xmx48m"},
                    *LIMIT, "--cpus=0.25", "--memory=128m", "--tmpfs", "/inbox:uid=10001,gid=10001,mode=0700,size=4m",
                    alias=role)
        self.start(name)

    def serve(self, role):
        profile = WORKLOADS[role]
        env = dict(profile["env"])
        if profile["db"]:
            env.update(self.db.runtime(role))
        if profile["image"] != "pc":
            env.update(self.keys.env(role), JAVA_TOOL_OPTIONS=JVM)
        else:
            env.update(JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=1 -Xmx48m")
        share = role + "-mail" if role in ("identity", "merchant") else None
        cid = self.create(role, self.images[profile["image"]], env, *LIMIT, "--cpus=" + str(profile["cpu"] / 1000),
                          "--memory=" + str(profile["memory"]) + "m", share=share, alias=None if share else role)
        if profile["image"] != "pc":
            docker("cp", "-a", "-", cid + ":/", data=self.keys.archive(role))
        self.start(role)
        if role in PORTS:
            host = docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
                          self.ids[share or role])
            self.ports.enter_context(browser_port(host, PORTS[role]))

    def setup(self):
        self.mark("network")
        pg = docker("image", "inspect", "-f", "{{.Id}}", "postgres:17.12")
        self.report["postgres"] = pg
        self.create("postgres", pg, dict(POSTGRES_PASSWORD=self.root_password,
                    POSTGRES_INITDB_ARGS="--auth-host=scram-sha-256 --auth-local=scram-sha-256"),
                    "--memory=768m", "--cpus=1", alias="postgres",
                    cmd=("postgres", "-c", "log_min_messages=panic", "-c", "log_min_error_statement=panic"))
        self.start("postgres")
        self.db.create()
        # Fail the first migration against a non-empty schema lacking Flyway history.
        self.sql("identity", "CREATE TABLE public.pc_blocker (n int);")
        try:
            self.db.migrate()
        except RuntimeError as err:
            require(str(err) == "Job failed: identity" and not self.db.ready, "Unexpected failure")
        else:
            raise RuntimeError("Migration did not block startup")
        self.sql("identity", "DROP TABLE public.pc_blocker;")
        self.mark("migration-blocked")
        self.db.execute("trade", "migrate", PC_PREVIOUS="true")
        self.report["previous"] = int(self.sql("trade", "SELECT count(*) FROM public.flyway_schema_history;"))
        require(self.report["previous"] == 15, "Upgrade starting version")
        self.report["versions"] = self.db.migrate()
        self.mark("migrated")
        rejected = 0
        for db in VERSIONS:
            env = WORKLOADS[db]["env"]
            user = env["SPRING_DATASOURCE_USERNAME"]
            other = {"trade": "merchant", "merchant": "identity", "identity": "trade"}[db]
            require(self.sql(db, "SELECT current_user;", user) == user, "Runtime role")
            try:
                self.sql(other, "SELECT current_user;", user)
            except RuntimeError as exc:
                require(str(exc) == "Docker exec failed: 2", "Unexpected cross-database failure")
                rejected += 1
            else:
                raise RuntimeError("Cross-database login")
        self.report["crossDbDenied"] = rejected
        for role in ("identity", "merchant"):
            self.inbox(role)
        self.db.prepare()
        self.proof = Proof(self.db)
        require(self.db.migrate() == self.report["versions"], "Repeat migration")
        self.db.prepare()
        self.mark("prepared-twice")
        for name in ("identity", "trade", "merchant", "gateway", "buyer-pc", "merchant-pc", "platform-pc"):
            self.serve(name)
        self.report["pages"] = inventory()
        self.report["http"] = verify_http(self.report["pages"])
        self.boundary()
        self.sample("ready")

    def boundary(self):
        results = {}
        for path, status in (("/api/buyer/status", 401), ("/internal/buyer/status", 404),
                             ("/submit", 404), ("/deliver", 404)):
            conn = http.client.HTTPConnection("127.0.0.1", 9080, timeout=4)
            try:
                conn.request("GET", path)
                results[path] = conn.getresponse().status
                require(results[path] == status, "Unexpected gateway exposure")
            finally:
                conn.close()
        self.report["gatewayBoundary"] = results
        self.mark("boundaries")

    def sample(self, label):
        by_id = {cid: name for name, cid in self.ids.items() if cid in self.containers and not name.startswith("job-")}
        lines = docker("stats", "--no-stream", "--no-trunc", "--format", "{{.ID}} {{.CPUPerc}} {{.MemUsage}}",
                       *by_id, timeout=20)
        values = {}
        for line in lines.splitlines():
            cid, cpu, mem = line.split(" ", 2)
            values[by_id[cid]] = {"cpu": cpu, "memory": mem}
        require(len(values) == 10, "Resource sample")
        self.report.setdefault("samples", {})[label] = dict(at=datetime.now(timezone.utc).isoformat(), values=values)

    def take(self, box, email):
        require((box, email) in {("identity", name + "@example.invalid") for name in
                                ("owner", "employee", "orders", "review")} | {("merchant", "employee@example.invalid")},
                "Unexpected synthetic recipient")
        for _ in range(12):
            result = subprocess.run(["docker", "exec", "-i", self.ids[box + "-mail"],
                                     "java", "-cp", "/app.jar", "Inbox", "take"],
                                    input=email.encode(), capture_output=True, timeout=5)
            if result.returncode == 0:
                domain, purpose, address, token = result.stdout.decode().split("\n")
                expected = {"orders": ("BUYER", "LOGIN"), "review": ("PLATFORM", "INVITE"),
                            "owner": ("MERCHANT", "ACTIVATE"), "employee":
                            ("MERCHANT", "STAFF" if box == "merchant" else "ACTIVATE")}
                require(address == email and (domain, purpose) == expected[email.split("@")[0]], "Wrong letter")
                return token
            require(result.returncode == 1, "Inbox unavailable")
            time.sleep(0.25)
        raise TimeoutError("Missing synthetic letter")

    def controls(self, child):
        commands = iter(["stop-trade", "start-trade", "restart", "done"])
        lines = queue.Queue()
        def receive():
            for line in child.stdout:
                lines.put(line)
            lines.put(None)
        threading.Thread(target=receive, daemon=True).start()
        sent = 0
        while True:
            line = lines.get(timeout=130)
            require(line and len(line) < 4096, "Browser control closed")
            request = json.loads(line)
            op = request["cmd"]
            value = True
            if op == "mail":
                value = self.take(request["box"], request["email"])
                sent += 1
            else:
                require(op == next(commands), "Wrong browser step")
                self.mark(op)
                if op == "stop-trade":
                    docker("stop", "-t", "12", self.ids["trade"])
                elif op == "start-trade":
                    self.start("trade")
                elif op == "restart":
                    self.sample("before-restart")
                    self.proof.before_restart()
                    for name in ("merchant", "identity"):
                        docker("stop", "-t", "35", self.ids[name])
                    for name in ("identity", "merchant"):
                        self.start(name)
                    self.proof.after_restart()
                elif op == "done":
                    counts = request["counts"]
                    require(sent == 6 and all(re.fullmatch("[a-zA-Z0-9_-]{1,48}", k)
                            and type(v) is int and 0 <= v <= 100000 for k,v in counts.items()), "Unsafe counts")
                    self.report["browser"] = counts
                    self.report["mailCount"] = sent
                    return
            child.stdin.write(json.dumps({"value": value}) + "\n")
            child.stdin.flush()

    def browse(self):
        child = subprocess.Popen(["node", "web/tests/imageJourney.mjs"], text=True, stdin=subprocess.PIPE,
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, cwd=ROOT)
        try:
            self.controls(child)
            child.stdin.close()
            require(child.wait(timeout=15) == 0, "Browser exit")
        finally:
            if child.poll() is None:
                child.kill()
                child.wait(timeout=10)
            for stage in re.findall(r"^imageJourney [a-zA-Z0-9_-]+ line [0-9]+$", child.stderr.read(), re.M):
                print(stage, flush=True)
        self.report["database"] = self.proof.finish()
        self.sample("complete")
        self.mark("verified")

    def counters(self):
        counts = {}
        for name, pattern in {
            "gateway": r"ingress request=[a-f0-9-]+ route=([\w-]+) result=(\d+)",
            "trade": r"order-read request=[a-f0-9-]+ count=\d+ result=(\d+)",
            "merchant": r"merchant request=[a-f0-9-]+ route=([\w-]+) result=(\d+)",
            "identity": r"(status|merchant-online-check|online-check) request=[a-f0-9-]+ (?:count=\d+ )?result=(\w+)",
        }.items():
            if name not in self.ids:
                continue
            raw = subprocess.run(["docker", "logs", self.ids[name]], timeout=20, capture_output=True)
            text = (raw.stdout + raw.stderr).decode(errors="replace")
            require(not re.search(r"example\.invalid|BEGIN (?:RSA )?PRIVATE KEY|eyJ[\w-]+\.[\w-]+\.[\w-]+"
                                  r"|[a-f0-9-]{36}\.[a-zA-Z0-9_-]{43}|[?&](code|password|otp)=", text),
                    "Sensitive output in " + name)
            counts[name] = dict(Counter("/".join(m.groups()) for m in re.finditer(pattern, text)))
        self.report["calls"] = counts
        print("pc calls", counts, flush=True)
        return counts

    def close(self):
        self.ports.close()
        for cid in reversed(self.containers):
            if docker("inspect", "-f", '{{index .Config.Labels "nexamall.pc"}}', cid) == self.name:
                docker("rm", "-fv", cid)
        require(docker("network", "inspect", "-f", '{{index .Labels "nexamall.pc"}}', self.name) == self.name,
                "Lost network ownership")
        docker("network", "rm", self.name)
        require(not docker("ps", "-aq", "--filter", "label=" + self.label)
                and not docker("network", "ls", "-q", "--filter", "label=" + self.label), "Resources remain")
        self.report["cleaned"] = True
        self.mark("cleaned")


def main():
    revision = subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip()
    require(not subprocess.check_output(["git", "status", "--porcelain"])
            and revision == os.environ.get("GITHUB_SHA"), "Unverified checkout")
    report = dict(revision=revision, runner=preflight(), elapsed={}, cleaned=False, status="incomplete")
    lab = Lab(report)
    docker("network", "create", "--internal", "--driver", "bridge", "--label", lab.label, lab.name)
    try:
        try:
            lab.setup()
            lab.browse()
        finally:
            calls = lab.counters()
        require(calls["trade"] == {"200": 5} and calls["gateway"].get("buyer-orders/503") == 1
                and any(k.endswith("/403") for k in calls["merchant"])
                and {"online-check/active", "merchant-online-check/active"} <= calls["identity"].keys(),
                "Traffic evidence mismatch")
        report["status"] = "passed"
    finally:
        try:
            lab.close()
        finally:
            (OUT / "lab.json").write_text(json.dumps(report, indent=2), encoding="utf-8")


if __name__ == "__main__":
    def interrupt(*_):
        raise InterruptedError("Interrupted")
    signal.signal(signal.SIGTERM, interrupt)
    try:
        main()
    except Exception as exc:
        # Neither subprocess diagnostics nor arbitrary returned values belong in CI.
        import traceback
        frames = [f"{Path(f.filename).name}:{f.lineno}" for f in traceback.extract_tb(exc.__traceback__)]
        safe = str(exc) if type(exc) in (RuntimeError, TimeoutError) and re.fullmatch(r"[\w .:-]{1,100}", str(exc)) else ""
        print("pc lab failed", type(exc).__name__, safe, frames, flush=True)
        raise SystemExit(1) from None
