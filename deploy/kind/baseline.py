"""Run after accept.py --install in a fresh dedicated lab."""
from contextlib import nullcontext
import json
import re
import time

from balance import upgrade
from lab import APPS, ROOT, get, k, owned, preflight, require, single_node
import metrics
from migrate import REV, image, sql, verify_images
from network import OBSERVE, SCRAPE_TARGETS
import resident
from scenario import expect

WINDOW = 20
WARMUP = 15
ORDERS = 5


def deploy(enabled):
    flag = 'metrics.enabled=' + str(enabled).lower()
    for service, options in (
            ('inventory', ('server.replicas=1',)),
            ('channel', ('server.replicas=1',)),
            ('payment', ('server.replicas=1', 'worker.replicas=1')),
            ('trade', ('api.replicas=1', 'worker.replicas=1'))):
        upgrade(service, flag, *options)
        if service != 'trade':
            k('-n', APPS, 'rollout', 'status', 'deploy/' + service, '--timeout=120s')


def targets(enabled):
    pods = get('pods')['items']
    result = {}
    for _, service, role in SCRAPE_TARGETS:
        key = f'{service}-{role}'
        active = [p for p in pods if not p['metadata'].get('deletionTimestamp')
                  and p['metadata'].get('labels', {}).get('app') == service
                  and p['metadata']['labels'].get('role') == role]
        require(len(active) == 1, key + ' requires one Pod')
        pod = active[0]
        container, = pod['spec']['containers']
        status, = pod['status']['containerStatuses']
        require(status['ready'] and container['image'] == image(service), key + ' readiness or image mismatch')
        require(('--nm.metrics.enabled=true' in container.get('args', [])) == enabled,
                key + ' wrong instrumentation mode')
        result[key] = dict(pod=pod['metadata']['name'], ip=pod['status']['podIP'],
                           container=status['containerID'], image=status['imageID'],
                           resources=container['resources'], restarts=status['restartCount'])
    return result


def counters(pod):
    # Both snapshots include the cost of the same short kubectl exec in the application cgroup.
    output = k('-n', APPS, 'exec', pod, '--', 'sh', '-ec',
               'cd /sys/fs/cgroup; date +%s%N; cat memory.current cpu.stat', timeout=15)
    stamp, memory, *stats = output.splitlines()
    usage = dict(row.split() for row in stats)['usage_usec']
    return dict(unix_ns=int(stamp), memory_bytes=int(memory), cpu_usec=int(usage))


def measure(enabled):
    deploy(enabled)
    preflight()
    group = targets(enabled)
    print('Idle baseline metrics=', enabled, 'warmup_s=', WARMUP, flush=True)
    with metrics.scraper() if enabled else nullcontext() as scrape:
        def collect():
            for pod in group.values():
                require('jvm_memory_' in scrape(pod['ip']), 'Missing JVM metrics during sampling')

        if enabled:
            collect()
        time.sleep(WARMUP)
        preflight()
        start, due = {}, {}
        for key, pod in group.items():
            start[key] = counters(pod['pod'])
            due[key] = time.monotonic() + WINDOW
        if enabled:
            time.sleep(max(0, min(due.values()) - WINDOW / 2 - time.monotonic()))
            collect()
        rows = {}
        for key, pod in group.items():
            time.sleep(max(0, due[key] - time.monotonic()))
            end = counters(pod['pod'])
            elapsed = (end['unix_ns'] - start[key]['unix_ns']) / 1e9
            cpu = (end['cpu_usec'] - start[key]['cpu_usec']) / 1e6
            require(WINDOW <= elapsed < WINDOW + 5 and cpu >= 0, key + ' invalid sampling window')
            rows[key] = dict(pod=pod['pod'], image=pod['image'], resources=pod['resources'],
                             start=start[key], end=end, elapsed_seconds=elapsed,
                             cpu_seconds=cpu, mean_cpu_cores=round(cpu / elapsed, 6))
    require(targets(enabled) == group, 'Pods changed during sampling')
    return dict(scrapes_per_pod=int(enabled), samples=rows)


def calls(text, service, role, protocol, method, status):
    """Check the entire counter family but compare only the fixed business operation."""
    counts = []
    for line in text.splitlines():
        if not line.startswith('nm_calls_seconds_count{'):
            continue
        tags = dict(re.findall(r'[{,](\w+)="([^"]*)"', line))
        require(set(tags) == {'service', 'role', 'method', 'protocol', 'status'}
                and tags['service'] == service and tags['role'] == role,
                'Unapproved call dimensions')
        if tags['method'] != method:
            continue
        require(tags['protocol'] == protocol and tags['status'] == status,
                'Unexpected transport or response')
        counts.append(float(line.split('}', 1)[1].split()[0]))
    require(len(counts) == 1, method + ' should have exactly one series')
    return dict(series=len(counts), count=counts[0])


def cardinality():
    preflight()
    require(not get('pods', OBSERVE, '-l', 'app=prometheus')['items'], 'Collector still present')
    group = targets(True)
    seen = set()
    snapshots = []
    with resident.client() as post:
        def submit(index):
            response = post('/submit', dict(buyer=7, key=f'baseline-{index}', items='1:87:1'))
            match = re.fullmatch(r'purchase=([0-9a-f-]{36}) status=AWAITING_PAYMENT', response)
            require(match and match[1] not in seen, 'Expected a new reserved purchase')
            seen.add(match[1])

        submit(1)
        expect('inventory', 'select available,reserved from inventory', '9|1')
        with metrics.scraper() as scrape:
            for count in (1, ORDERS):
                while len(seen) < count:
                    submit(len(seen) + 1)
                row = dict(orders=count)
                for service, role, protocol, method, status in (
                        ('trade', 'api', 'http', 'submit', '200'),
                        ('inventory', 'server', 'grpc', 'Reserve', 'OK')):
                    text = scrape(group[f'{service}-{role}']['ip'])
                    require('baseline-' not in text and not any(p in text for p in seen),
                            'Business key leaked to metrics')
                    row[method] = calls(text, service, role, protocol, method, status)
                    # A concurrent recovery may replay an idempotent Reserve RPC.
                    actual = row[method]['count']
                    require(actual == count if method == 'submit' else actual >= count,
                            method + ' count mismatch')
                snapshots.append(row)
    require(targets(True) == group, 'Pods changed during order samples')
    expect('trade', "select count(*) from trade.purchase where phase='AWAITING_PAYMENT'", str(ORDERS))
    expect('inventory', 'select available,reserved from inventory', f'{10-ORDERS}|{ORDERS}')
    expect('inventory', "select count(*) from inventory_reservation where status='RESERVED'", str(ORDERS))
    return dict(first_submit_without_collector=True, reserved_units=ORDERS, snapshots=snapshots)


def verify():
    owned()
    preflight()
    verify_images(nodes=True)
    expect('trade', 'select count(*) from trade.purchase', '0')
    expect('inventory', 'select count(*) from inventory', '0')
    report = dict(revision=REV, topology='single' if single_node() else 'four',
                  warmup_seconds=WARMUP, requested_window_seconds=WINDOW)
    report['disabled'] = measure(False)
    report['enabled'] = measure(True)
    for key, old in report['disabled']['samples'].items():
        new = report['enabled']['samples'][key]
        require(old['image'] == new['image'] and old['resources'] == new['resources'],
                key + ' image or resource settings changed')
    preflight()
    metrics.verify()
    sql('inventory', 'insert into inventory values (1,87,10,0)')
    report['calls'] = cardinality()
    path = ROOT / 'target/lab/baseline.json'
    path.parent.mkdir(parents=True, exist_ok=True)
    payload = json.dumps(report, sort_keys=True, indent=2, allow_nan=False)
    path.write_text(payload + '\n', encoding='utf-8')
    print(payload, flush=True)


if __name__ == '__main__':
    verify()
