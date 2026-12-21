"""D.5 fixed open-loop load, run once inside the tokenless mall client Pod."""
from collections import Counter, deque
from concurrent.futures import ThreadPoolExecutor, wait, FIRST_COMPLETED
from dataclasses import dataclass, field
from http.client import HTTPConnection, HTTPException
import json
import re
import signal
import time

PLAN = (('warmup', 25, 5), ('step', 45, 150), ('steady', 75, 150), ('cooldown', 125, 3))
WINDOW = 5
LIMIT = 8
SECOND = 1_000_000_000
PAID = re.compile(rb'purchase=[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12} status=PAID')
POD = re.compile(r'trade-api-[a-z0-9]{1,10}-[a-z0-9]{5}')


def query():
    """Never follow redirects, reuse a socket, retry or return identifiers from the body."""
    connection = HTTPConnection('trade-api', 9080, timeout=2)
    try:
        connection.request('POST', '/query', b'buyer=7&key=resident',
                           {'Content-Type': 'application/x-www-form-urlencoded', 'Connection': 'close'})
        with connection.getresponse() as response:
            if response.status != 200:
                return 'http_503' if response.status == 503 else 'http_other', None
            if not PAID.fullmatch(response.read(128)):
                return 'invalid_response', None
            pod = response.getheader('X-NM-Pod', '')
            if not POD.fullmatch(pod):
                return 'invalid_pod', None
            return 'ok', pod
    except TimeoutError:
        return 'timeout', None
    except (OSError, HTTPException):
        return 'transport', None
    finally:
        connection.close()


def timed_query():
    start = time.monotonic_ns()
    result, pod = query()
    return result, pod, time.time_ns() // 1_000_000, time.monotonic_ns() - start


@dataclass
class Stats:
    phase: str
    start_ms: int
    seconds: int
    rps: int
    latencies: list = field(default_factory=list)
    failures: Counter = field(default_factory=Counter)
    pods: Counter = field(default_factory=Counter)
    first_ms: dict = field(default_factory=dict)

    def add(self, sample):
        outcome, pod, completed_ms, elapsed_ns = sample
        if outcome != 'ok':
            self.failures[outcome] += 1
            return
        self.pods[pod] += 1
        self.first_ms[pod] = min(completed_ms, self.first_ms.get(pod, completed_ms))
        self.latencies.append(elapsed_ns)

    def report(self):
        # Nearest-rank on raw successes, including when aggregating a whole phase.
        times = sorted(self.latencies)
        ok = len(times)
        errors = sum(self.failures.values())
        sent = ok + errors
        planned = self.seconds * self.rps

        def percentile(p):
            return round(times[(ok * p + 99) // 100 - 1] / 1_000_000, 3) if ok else None

        return dict(phase=self.phase, start_ms=self.start_ms, end_ms=self.start_ms + self.seconds * 1000,
                    seconds=self.seconds, rps=self.rps, planned=planned, sent=sent, ok=ok, errors=errors,
                    dropped=planned - sent, throughput=round(ok / self.seconds, 3),
                    p95_ms=percentile(95), p99_ms=percentile(99), pods=self.pods,
                    first_ms=self.first_ms, failures=self.failures)


def emit(record):
    print(json.dumps(record, separators=(',', ':'), sort_keys=True, allow_nan=False), flush=True)


def run():
    pending = {}
    windows = deque()
    phases = {}
    first = {}

    def collect():
        for future, window in list(pending.items()):
            if future.done():
                sample = future.result()
                window.add(sample)
                phases[window.phase].add(sample)
                del pending[future]
        while windows and all(w is not windows[0] for w in pending.values()):
            emit(dict(kind='window', **windows.popleft().report()))

    with ThreadPoolExecutor(max_workers=LIMIT) as pool:
        origin = time.time_ns() // 1_000_000
        start = time.monotonic_ns()
        offset = 0
        for phase, seconds, rate in PLAN:
            phases[phase] = Stats(phase, origin + offset * 1000, seconds, rate)
            for _ in range(seconds // WINDOW):
                window = Stats(phase, origin + offset * 1000, WINDOW, rate)
                base = start + offset * SECOND
                for slot in range(WINDOW * rate):
                    due = base + slot * SECOND // rate
                    remaining = due - time.monotonic_ns()
                    if remaining > 0:
                        time.sleep(remaining / SECOND)
                    collect()
                    # Skip expired slots and saturation. Never queue catch-up bursts.
                    if len(pending) < LIMIT and time.monotonic_ns() < base + (slot + 1) * SECOND // rate:
                        pending[pool.submit(timed_query)] = window
                offset += WINDOW
                windows.append(window)
        remaining = start + offset * SECOND - time.monotonic_ns()
        if remaining > 0:
            time.sleep(remaining / SECOND)
        while pending:
            wait(pending, return_when=FIRST_COMPLETED)
            collect()
        collect()
    for stats in phases.values():
        for pod, stamp in stats.first_ms.items():
            first[pod] = min(stamp, first.get(pod, stamp))
    emit(dict(kind='summary', start_ms=origin, end_ms=origin + offset * 1000, first_ms=first,
              phases={name: stats.report() for name, stats in phases.items()}))


if __name__ == '__main__':
    # The Linux Pod also needs a hard bound for DNS or an unresponsive peer.
    signal.alarm(285)
    run()
