"""Helm-only isolated observability stack. Never mounts a Kubernetes API token."""
from contextlib import contextmanager, ExitStack
import base64
import json
import math
import re
import shutil
import subprocess
import sys
from threading import Event, Thread
import time
from urllib.parse import urlencode
from urllib.request import urlopen

import lab
from lab import APPS, NAME, CONFIG, ROOT, apply, get, k, require, run, wait_for
import metrics
import fault
from network import OBSERVE, SCRAPE_TARGETS, labels, peer, policy
from migrate import REV, sql, verify_images
from balance import upgrade
import resident
import takeover
import scenario

CHART = ROOT / 'deploy/observe'
OUT = ROOT / 'target/lab'
ROUTES = {
    'prometheus': {'discovery': 8000, 'alertmanager': 9093},
    'alertmanager': {'discovery': 8000},
    'collector': {'tempo': 4318, 'loki': 3100},
    'grafana': {'tempo': 3200, 'loki': 3100, 'prometheus': 9090}
}


def policies():
    dns = dict(to=[peer('kube-system', {'k8s-app': 'kube-dns'})],
               ports=[dict(protocol=p, port=53) for p in ('UDP', 'TCP')])
    for src, targets in ROUTES.items():
        routes = [dict(to=[peer(OBSERVE, dict(app=dst))], ports=[dict(port=port)])
                  for dst, port in targets.items()]
        yield policy('send-' + src, OBSERVE, podSelector=dict(matchLabels=dict(app=src)),
                     policyTypes=['Egress'], egress=[dns, *routes])
        for dst, port in targets.items():
            yield policy('receive-' + dst + '-' + src, OBSERVE, podSelector=dict(matchLabels=dict(app=dst)),
                         policyTypes=['Ingress'], ingress=[{'from': [peer(OBSERVE, dict(app=src))],
                                                           'ports': [dict(port=port)]}])
    yield policy('receive-otlp', OBSERVE, podSelector=dict(matchLabels=dict(app='collector')),
                 policyTypes=['Ingress'], ingress=[{'from': [peer(APPS, labels(t)) for t in SCRAPE_TARGETS],
                                                   'ports': [dict(port=4318)]}])
    for t in SCRAPE_TARGETS:
        yield policy('otlp-' + t[1] + '-' + t[2], APPS, podSelector=dict(matchLabels=labels(t)),
                     policyTypes=['Egress'], egress=[dict(to=[peer(OBSERVE, dict(app='collector'))],
                                                         ports=[dict(port=4318)])])


def install(report):
    lab.owned()
    lab.preflight()
    verify_images(nodes=True)
    metrics.setup()
    apply(*policies())
    manifest = run('helm', 'template', 'lab', str(CHART), '-n', OBSERVE)
    images = sorted(set(re.findall(r'^ +image: ([\w./-]+:[\w.-]+)\s*$', manifest, re.M)))
    require(len(images) == 7 and all(not i.endswith(':latest') for i in images), 'Image versions')
    for image in images:
        lab.preflight()
        print('Loading', image, flush=True)
        run('docker', 'pull', image)
        report['tools'][image] = run('docker', 'image', 'inspect', '--format', '{{index .RepoDigests 0}}', image)
    run('docker', 'run', '--rm', '--network=none', '--memory=256m', '--cpus=1',
        '-v', str(CHART) + ':/rules:ro', '-w', '/rules', '--entrypoint', '/bin/promtool',
        'prom/prometheus:v3.5.0', 'test', 'rules', 'rules-test.yml')
    lab.load_images(*images)
    lab.preflight()
    run('helm', '--kubeconfig', CONFIG, '--kube-context', 'kind-' + NAME, '-n', OBSERVE,
        'upgrade', '--install', 'lab', str(CHART), '--wait', '--timeout', '4m', timeout=280)


def rollout(workers=1, *extra):
    for service, options in [('inventory', []), ('channel', []), ('payment', ['worker.replicas=1']),
                             ('trade', ['api.replicas=1', 'worker.replicas=' + str(workers), *extra])]:
        upgrade(service, 'metrics.enabled=true', 'tracing.enabled=true', *options)
        if service != 'trade':
            k('-n', APPS, 'rollout', 'status', 'deploy/' + service, '--timeout=120s')


@contextmanager
def forward(service, port):
    # Random loopback port, scoped to the dedicated lab. No NodePort or ingress.
    with subprocess.Popen(['kubectl', '--kubeconfig', CONFIG, '--context', 'kind-' + NAME, '-n', OBSERVE,
                           'port-forward', '--address=127.0.0.1', 'deployment/' + service, ':' + str(port)],
                          stdout=subprocess.PIPE, text=True) as proc:
        try:
            line = proc.stdout.readline()
            match = re.match(r'Forwarding from 127.0.0.1:(\d+)', line)
            require(match, service + ' port-forward failed')
            def request(path, data=None, **params):
                url = 'http://127.0.0.1:' + match[1] + path
                if params:
                    url += '?' + urlencode(params)
                with urlopen(url, None if data is None else json.dumps(data).encode(), timeout=10) as response:
                    return json.load(response)
            yield request
        finally:
            proc.terminate()


def sample(pods, deployments, changes):
    targets, lines = [], []
    for _, service, role in SCRAPE_TARGETS:
        tag = f'{{service="{service}",role="{role}"}}'
        group = [p for p in pods if p['metadata']['labels'].get('app') == service and
                 p['metadata']['labels'].get('role') == role and not p['metadata'].get('deletionTimestamp')]
        limits = None
        ready = restarts = 0
        for p in group:
            status = p.get('status', {})
            limits = p['spec']['containers'][0]['resources']['limits']
            restarts += sum(c['restartCount'] for c in status.get('containerStatuses', []))
            if not any(c['type'] == 'Ready' and c['status'] == 'True' for c in status.get('conditions', [])):
                continue
            ready += 1
            targets.append(dict(targets=[status['podIP'] + ':9464'], labels=dict(pod=p['metadata']['name'], app=service)))
        name = service if role == 'server' else service + '-' + role
        replicas = deployments.get(name, 0)
        previous, count = changes.get(name, (replicas, 0))
        changes[name] = replicas, count + int(previous != replicas)
        values = dict(ready=ready, restarts=restarts, replicas=replicas, scale_changes_total=changes[name][1])
        if limits:
            cpu = limits['cpu']
            values['cpu_limit_cores'] = int(cpu[:-1]) / 1000 if cpu.endswith('m') else float(cpu)
            values['memory_limit_bytes'] = int(limits['memory'].removesuffix('Mi')) * 1048576
        lines.extend(f'nm_lab_{key}{tag} {value}\n' for key, value in values.items())
    return dict(targets=targets, metrics=''.join(lines))


@contextmanager
def publish(control, report):
    stop, failures, changes = Event(), [], {}
    def loop():
        try:
            while not stop.is_set():
                pods = get('pods')['items']
                deployments = {d['metadata']['name']: d['spec']['replicas'] for d in get('deployments')['items']}
                control('/refresh', sample(pods, deployments, changes))
                report['min_available_gib'] = min(report['min_available_gib'], round(lab.headroom(), 2))
                if stop.wait(4):
                    break
        except Exception as exc:
            failures.append(exc)
    task = Thread(target=loop, daemon=True)
    task.start()
    try:
        yield
    finally:
        stop.set()
        task.join(15)
    if failures:
        raise failures[0]
    require(not task.is_alive(), 'Discovery did not exit')

def prom(grafana, expression):
    result = grafana('/api/datasources/proxy/uid/prometheus/api/v1/query', query=expression)
    return [dict(labels=row['metric'], at=row['value'][0], value=float(row['value'][1]))
            for row in result['data']['result'] if math.isfinite(float(row['value'][1]))]


def dashboards(grafana, report):
    report['queries'] = queries = {}
    for file in sorted((CHART / 'dashboards').glob('*.json')):
        dashboard = grafana('/api/dashboards/uid/' + file.stem)['dashboard']
        panels = queries[file.stem] = []
        for panel in dashboard['panels']:
            unit = panel['fieldConfig']['defaults']['unit']
            for target in panel['targets']:
                expr = target['expr']
                samples = prom(grafana, expr)
                source = 'instant'
                if not samples and target.get('range'):
                    # After SIGKILL the live set can legitimately lose the sole counter.
                    # Query the original expression over the incident window, preserving gaps.
                    end = int(time.time())
                    result = grafana('/api/datasources/proxy/uid/prometheus/api/v1/query_range',
                                     query=expr, start=end - 300, end=end, step=5)
                    source = 'last finite samples within 5m'
                    for series in result['data']['result']:
                        for stamp, value in reversed(series['values']):
                            if math.isfinite(float(value)):
                                samples.append(dict(labels=series['metric'], at=stamp, value=float(value)))
                                break
                print(file.stem, panel['title'], unit, 'samples', len(samples), flush=True)
                panels.append(dict(title=panel['title'], unit=unit, expr=expr, samples=samples, source=source))
        require(panels and all(p['samples'] for p in panels), 'Empty dashboard ' + file.stem)
    require(len(queries) == 5, 'Missing dashboards')
    require(not prom(grafana, 'nm_ledger_pending{queue="missing"}'), 'No-data semantics')
    for balance, expected in dict(paid=19500, held=0, refunded=7500, net=12000).items():
        actual = prom(grafana, 'max(nm_ledger_money_jpy{balance="' + balance + '"})')
        require(len(actual) == 1 and actual[0]['value'] == expected, 'Money mismatch: ' + balance)


def logs(grafana, purchase):
    data = grafana('/api/datasources/proxy/uid/loki/loki/api/v1/query_range',
                   query='{service_name=~"trade|payment"} | purchase_id="' + purchase + '"',
                   start=str(time.time_ns() - 900_000_000_000), end=str(time.time_ns()), limit=200)
    keys = ['service_name', 'nm_role', 'nm_instance', 'purchase_id', 'refund_id', 'refund_line_id',
            'generation', 'event_id', 'trace_id', 'span_id']
    return sorted([dict(ns=row[0], event=row[1], **{k: stream['stream'].get(k) for k in keys})
                   for stream in data['data']['result'] for row in stream['values']], key=lambda row: row['ns'])


def audit_trace(grafana, report, purchase):
    events = report['events'] = logs(grafana, purchase)
    print('Correlated logs', [e['event'] for e in events], flush=True)
    require(any(e['event'] == 'restock.finished' and e['refund_id'] for e in events), 'No restock evidence')
    origin = sql('trade', 'SELECT origin_context FROM trade.purchase').split('-')[1]
    traces = report['traces'] = {}
    for trace in {origin, *(e['trace_id'] for e in events if e['event_id'] or e['event'] == 'restock.finished')}:
        require(trace and re.fullmatch('[0-9a-f]{32}', trace), 'Missing native trace ID')
        result = grafana('/api/datasources/proxy/uid/tempo/api/traces/' + trace)
        spans = traces[trace] = []
        for batch in result.get('batches', result.get('resourceSpans', [])):
            for group in batch.get('scopeSpans', []):
                for span in group['spans']:
                    spans.append({k: span.get(k) for k in ('name', 'kind', 'spanId', 'parentSpanId', 'links')})
        print('Trace', trace, [s['name'] for s in spans], flush=True)
    verify_links(traces, origin)


def verify_links(traces, origin):
    spans = traces[origin]
    roots = {s['spanId'] for s in spans if s['name'] == 'http.submit'}
    clients = {s['spanId'] for s in spans if s['name'].endswith('/Reserve')
               and s['kind'] == 'SPAN_KIND_CLIENT' and s['parentSpanId'] in roots}
    require(clients and any(s['kind'] == 'SPAN_KIND_SERVER' and s['name'].endswith('/Reserve')
                            and s['parentSpanId'] in clients for s in spans), 'HTTP → client → server missing')
    # Tempo 2.8 JSON represents span and trace ID bytes in base64.
    publishers = {(base64.b64encode(bytes.fromhex(trace)).decode(), s['spanId'])
                  for trace, group in traces.items() for s in group if s['name'] == 'outbox.publish'}
    require(any((link['traceId'], link['spanId']) in publishers
                for group in traces.values() for s in group if s['name'] == 'inbox.receive'
                for link in s['links'] or []), 'No matching Kafka producer and consumer')


def seed():
    scenario.expect('trade', 'SELECT count(*) FROM trade.purchase', '0')
    scenario.expect('inventory', 'SELECT count(*) FROM inventory', '0')
    sql('inventory', 'INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,2,0),(3,87,9,0)')


def normal(post):
    purchase = takeover.transact(post)
    wait_for(lambda: sql('trade', 'select state from trade.refund_line') == 'RESTOCKED', 'Automatic restock')
    scenario.verify()
    return purchase


def ready(grafana, count):
    rows = prom(grafana, 'up{job="apps"} == 1')
    valid = prom(grafana, 'nm_ledger_refresh_ok == 1')
    return len(rows) == count and len(valid) == count - 3


def main(crash=False):
    report = dict(revision=REV, tools={}, min_available_gib=round(lab.headroom(), 2),
                  disk_gib=round(shutil.disk_usage(ROOT).free / 2**30, 2))
    OUT.mkdir(parents=True, exist_ok=True)
    try:
        install(report)
        if crash:
            rollout(2, 'worker.leaseSeconds=30', 'worker.pause=armed-restocked')
        else:
            rollout()
        takeover.audit_images()
        seed()
        with ExitStack() as stack:
            grafana = stack.enter_context(forward('grafana', 3000))
            control = stack.enter_context(forward('discovery', 8001))
            stack.enter_context(publish(control, report))
            wait_for(lambda: ready(grafana, 7 if crash else 6), 'Scrapes or ledger snapshot missing')
            with resident.client() as post:
                purchase = fault.replay(post, control, report) if crash else normal(post)
            time.sleep(18)
            if not crash:
                report['control_alerts'] = control('/alerts')
                require(not report['control_alerts'], 'Alert during normal refund')
            dashboards(grafana, report)
            audit_trace(grafana, report, purchase)
            if crash:
                fault.correlate(report)
    finally:
        (OUT / 'observe.json').write_text(json.dumps(report, indent=2, allow_nan=False) + '\n', encoding='utf-8')


if __name__ == '__main__':
    main(sys.argv[1:] == ['--fault'])
