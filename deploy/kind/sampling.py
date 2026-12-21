"""E.6. One in-flight read per stream. Skip missed deadlines instead of sending bursts."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import re
from threading import Event
import time

from lab import INFRA, k

INTERVAL_MS = 2500
NS = 1_000_000
# Mirror LedgerMetrics' age sources. Count disjoint task/line queues, not the overlapping
# recovery aggregate. Exclude future DUE timers, include leased work until completion.
PENDING = {
    'trade': """
        SELECT 'reservation' AS kind, phase_since AS since FROM trade.purchase WHERE phase='PREPARING'
        UNION ALL SELECT 'compensation',phase_since FROM trade.purchase
            WHERE phase IN ('COMPENSATING','CANCELLING','FAILING','CLOSING')
        UNION ALL SELECT 'confirmation',phase_since FROM trade.purchase p
            JOIN trade.line l ON p.id=l.purchase_id WHERE l.state='CONFIRMING'
        UNION ALL SELECT 'restock',status_since FROM trade.refund JOIN trade.refund_line USING(refund_id)
            WHERE status='REFUNDED' AND state='PENDING'
        UNION ALL SELECT 'payment_check',registered_at FROM trade.payment_review WHERE status<>'RESOLVED'
        UNION ALL SELECT 'refund_check',status_since FROM trade.refund WHERE status='PENDING'
        UNION ALL SELECT 'outbox',due_at FROM trade.work WHERE kind='PUBLISH' AND state<>'DONE'
        UNION ALL SELECT 'due',due_at FROM trade.work WHERE kind='DUE' AND state<>'DONE' AND due_at<=now()
        UNION ALL SELECT 'isolated',isolated_at FROM trade.isolated WHERE resolved_at IS NULL
    """,
    'payment': """
        SELECT 'outbox' AS kind,created_at AS since FROM payment.outbox WHERE sent_at IS NULL
    """,
}


def queue(service):
    query = f"""
        WITH pending AS ({PENDING[service]})
        SELECT kind,count(*),greatest(0,floor(extract(epoch FROM now()-min(since))*1000)),
               floor(extract(epoch FROM now())*1000)
        FROM pending GROUP BY GROUPING SETS ((kind),())
    """
    report = k('-n', INFRA, 'exec', '-i', 'postgres-0', '--', 'psql', '-XqAt', '-U', 'postgres',
               '-d', service, '-v', 'ON_ERROR_STOP=1', data=query, timeout=5, private=True)
    rows = {}
    for line in report.splitlines():
        kind, count, age, observed = line.split('|')
        rows[kind] = dict(count=int(count), oldest_ms=int(age), observed_ms=int(observed))
    total = rows.pop('')
    return dict(total, by_kind=rows)


def backlog():
    samples = {}
    for service in PENDING:
        try:
            samples[service] = queue(service)
        except Exception as exc:
            # Do not archive subprocess messages, SQL output or the environment.
            samples[service] = dict(error=type(exc).__name__)
    return samples


def probe(post):
    # The ClusterIP control channel never changes the separate headless round-robin sequence.
    reply = post('/probe', dict(target='cluster'))
    match = re.fullmatch(r'trace=([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}) errors=(\d+)', reply)
    if not match or int(match[2]) > 12:
        return dict(result='bad_reply')
    errors = int(match[2])
    return dict(result='rpc_error' if errors else 'ok', trace=match[1], calls=12, rpc_errors=errors)


def summarize(samples):
    """Pool raw HTTP successes only. Failures and missed slots always remain in the denominator."""
    times = sorted(row['elapsed_ns'] for row in samples if row['result'] == 'ok')
    ok = len(times)
    dropped = sum(row['result'] == 'dropped' for row in samples)
    sent = len(samples) - dropped

    def percentile(rank):
        return times[(rank * ok + 99) // 100 - 1] / NS if ok else None

    return dict(planned=len(samples), sent=sent, ok=ok, errors=sent-ok, dropped=dropped,
                p95_ms=percentile(95), p99_ms=percentile(99), below_100_successes=ok < 100)


def peaks(samples):
    result = {}
    for service in PENDING:
        valid = [row[service] for row in samples if 'count' in row.get(service, {})]
        result[service] = dict(observed=len(valid), missed=len(samples)-len(valid),
                               count=max((r['count'] for r in valid), default=None),
                               oldest_ms=max((r['oldest_ms'] for r in valid), default=None))
    return result


def collect(rows, measure, origin, period, stop):
    while not stop.is_set():
        due = origin + len(rows) * period
        delay = due - time.monotonic_ns()
        if delay > 0 and stop.wait(delay / 1e9):
            break
        started = time.monotonic_ns()
        if started >= due + period:
            rows.append(dict(result='dropped'))
            continue
        row = dict(start_ms=time.time_ns() // NS, late_ns=started-due)
        try:
            row.update(measure())
            row.setdefault('result', 'observed')
        except Exception as exc:
            row.update(result='request_error', error=type(exc).__name__)
        row.update(elapsed_ns=time.monotonic_ns()-started, end_ms=time.time_ns() // NS)
        rows.append(row)


def finish(rows, planned, start_ms, interval):
    # A request can finish after the block. Count only slots scheduled during the block.
    while len(rows) < planned:
        rows.append(dict(result='dropped'))
    for i, row in enumerate(rows):
        row.update(slot=i, due_ms=start_ms + i * interval)


@contextmanager
def window(output: dict, post):
    """Record a synchronous experiment, retaining partial evidence if the body raises."""
    stop = Event()
    samples, queues = [], []
    interval = INTERVAL_MS
    period = interval * NS
    with ThreadPoolExecutor(max_workers=2) as pool:
        start_ms = time.time_ns() // NS
        origin = time.monotonic_ns()
        output.update(start_ms=start_ms, interval_ms=interval, samples=samples, queues=queues,
                      request='POST /probe target=cluster', aborted=True)
        tasks = [pool.submit(collect, rows, fn, origin, period, stop)
                 for rows, fn in [(samples, lambda: probe(post)), (queues, backlog)]]
        try:
            yield
            output['aborted'] = False
        finally:
            stop.set()
            elapsed = time.monotonic_ns() - origin
            output.update(end_ms=time.time_ns() // NS, elapsed_ns=elapsed)
            for task in tasks:
                task.result()
            planned = (elapsed + period - 1) // period
            for rows in (samples, queues):
                finish(rows, planned, start_ms, interval)
            output.update(summary=summarize(samples), queue_peaks=peaks(queues),
                          drained_ms=time.time_ns() // NS)
