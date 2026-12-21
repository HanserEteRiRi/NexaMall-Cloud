"""Keep business recovery alive while only payment result consumption follows lag."""
import re
import time

from balance import upgrade
import keda_install
import lab
from lab import APPS, INFRA, apply, get, k, require, wait_for
import metrics
from migrate import REV, image, sql, verify_images
from network import OBSERVE, POSTGRES, KAFKA, labels, peer, policy
import observe
import replay_events
import resident
import scaling
import scenario
import takeover

CONSUMER = dict(app='trade', role='consumer')
SELECTOR = 'app=trade,role=consumer'


def policies():
    dns = dict(to=[peer('kube-system', {'k8s-app': 'kube-dns'})],
               ports=[dict(protocol=p, port=53) for p in ('UDP', 'TCP')])
    routes = []
    for dst, port in [(POSTGRES, 5432), (KAFKA, 9092)]:
        routes.append(dict(to=[peer(INFRA, labels(dst))], ports=[dict(port=port)]))
        sources = [peer(APPS, CONSUMER)]
        if dst == KAFKA:
            sources.append(peer(keda_install.NS, keda_install.OPERATOR))
        yield policy('results-to-' + dst[1], INFRA, podSelector=dict(matchLabels=labels(dst)),
                     policyTypes=['Ingress'], ingress=[{'from': sources, 'ports': [dict(port=port)]}])
    yield policy('consumer', APPS, podSelector=dict(matchLabels=CONSUMER), policyTypes=['Ingress', 'Egress'],
                 egress=[dns, *routes], ingress=[{'from': [peer(OBSERVE, dict(app='prometheus'))],
                                                 'ports': [dict(port=9464)]}])
    yield policy('results-scrape', OBSERVE, podSelector=dict(matchLabels=dict(app='prometheus')),
                 policyTypes=['Egress'], egress=[dict(to=[peer(APPS, CONSUMER)], ports=[dict(port=9464)])])


def deploy(elastic):
    upgrade('trade', 'worker.replicas=1', 'api.replicas=1', 'metrics.enabled=true',
            'results.isolated=true', 'results.keda=' + str(elastic).lower())
    k('-n', APPS, 'rollout', 'status', 'deployment/trade-results', '--timeout=180s')
    for name, tasks in [('trade-worker', 'due,publish,notice,check,refund,resume'), ('trade-results', 'results')]:
        container, = get('deploy/' + name)['spec']['template']['spec']['containers']
        require(container['image'] == image('trade') and '--trade.worker.tasks=' + tasks in container['args'],
                'Worker separation failed')
    if elastic:
        k('-n', APPS, 'wait', 'scaledobject/trade-results', '--for=condition=Ready', '--timeout=150s')
        wait_for(lambda: bool(get('hpa')['items']), 'Missing KEDA HPA')


def counters(scrape, name):
    try:
        text = scrape(get('pod/' + name)['status']['podIP'])
    except RuntimeError:
        return None  # A terminating Pod may disappear between list and scrape.
    result = {}
    for line in text.splitlines():
        if line.startswith(('nm_kafka_rebalances_total{', 'nm_kafka_inbox_total{')):
            tag = re.search(r'result="([A-Za-z_]+)"', line)
            if tag:
                result[tag[1].lower()] = int(float(line.split('}', 1)[1].split()[0]))
    return result


def point(scrape):
    row = scaling.sample('trade-results', SELECTOR, 'trade_worker')
    for name, pod in row['pods'].items():
        if pod['ready_ms'] and not pod['terminating']:
            pod['counters'] = counters(scrape, name)
    workers = takeover.workers()
    require(len(workers) == 1, 'Database worker unavailable')
    row['worker'] = next(iter(workers))
    row['recovery_age_s'] = float(sql('trade', """
        SELECT coalesce(max(extract(epoch FROM now()-status_since)),0) FROM trade.refund r
        WHERE status='PENDING' OR EXISTS
          (SELECT FROM trade.refund_line l WHERE l.refund_id=r.refund_id AND l.state='PENDING')
        """))
    row['offsets'] = replay_events.offsets()
    row['measured_ms'] = scaling.stamp()
    return row


def duplicate_delta(peaks, original, controlled):
    counts = {name: peak.get('duplicate', 0) - (original.get(name, {}).get('counters') or {}).get('duplicate', 0)
              for name, peak in peaks.items()}
    require(any(n > 0 for n in counts.values()), 'No duplicate observed')
    if controlled:
        require(any(n > 0 and name not in original for name, n in counts.items()),
                'New consumers did not process any backlog')
    return counts


def audit(report, controlled):
    points = report['timeline']
    scaling.check(points, controlled, 11 if controlled else 7)
    require(len({row['worker'] for row in points}) == 1, 'Unexpected database worker replacement')
    require(max(row['offsets']['total_lag'] for row in points) > 0, 'No backlog measured')
    require(points[-1]['offsets']['committed'] == report['producer']['end'], 'Not all partitions committed')
    require(all(not row['recovery_age_s'] for row in points), 'Unexpected recovery work')
    # Only observed lower bounds. A scale-down can remove counters after the last scrape.
    peaks = {}
    for row in points:
        for name, pod in row['pods'].items():
            totals = peaks.setdefault(name, {})
            for key, value in (pod.get('counters') or {}).items():
                totals[key] = max(value, totals.get(key, 0))
    report['per_pod_peak'] = peaks
    report['duplicates_seen'] = duplicate_delta(peaks, report['baseline']['pods'], controlled)
    if controlled:
        require(any(e['reason'] == 'SuccessfulRescale' for e in report['events']), 'Missing KEDA events')
        require(sum(1 for c in peaks.values() if c.get('assigned')) >= 2, 'No new partition assignment')
    scenario.expect('trade', 'select count(*) from trade.isolated', '0')


def trial(scrape, number, report):
    controlled = number == 2
    before = report['baseline'] = point(scrape)
    report['prior_duplicates'] = sum((p.get('counters') or {}).get('duplicate', 0) for p in before['pods'].values())
    require(before['offsets']['total_lag'] == 0 and before['ready'] == 1, 'Unclean trial start')
    report['producer'] = replay_events.publish(number)
    items = report['timeline'] = []
    deadline = time.monotonic() + 540
    while time.monotonic() < deadline:
        start = time.monotonic()
        row = point(scrape)
        items.append(row)
        lag = row['offsets']['total_lag']
        print('results', number, row['requested'], row['ready'], lag, row['db']['connections'], flush=True)
        if lag == 0:
            report.setdefault('caught_up_by_ms', row['measured_ms'])
            if row['requested'] == row['ready'] == 1 and len(row['pods']) == 1:
                if not controlled or row['measured_ms'] - report['caught_up_by_ms'] >= 70000:
                    break
        time.sleep(max(0, start + 5 - time.monotonic()))
    else:
        raise RuntimeError('Consumer trial did not stabilize within 540 seconds')
    report['events'] = scaling.events('results-by-lag')
    audit(report, controlled)
    scenario.verify(check_offsets=lambda: verified_offsets(report['producer']['end']))


def verified_offsets(expected):
    info = replay_events.offsets()
    require(info['committed'] == expected == info['end'], 'Offsets diverged after recovery')
    require(sum(info['lag']) == 0, 'Lingering lag')


def main():
    lab.owned()
    lab.preflight()
    verify_images(nodes=True)
    require(lab.single_node(), 'Use the isolated Actions runner')
    metrics.setup()
    apply(*policies())
    report = dict(revision=REV, fixed={}, elastic={}, keda=keda_install.install())
    try:
        upgrade('payment', 'worker.replicas=1')
        deploy(False)
        takeover.audit_images()
        observe.seed()
        with resident.client() as post:
            observe.normal(post)
        with metrics.scraper() as scrape:
            trial(scrape, 1, report['fixed'])
            deploy(True)
            trial(scrape, 2, report['elastic'])
    finally:
        scaling.save('keda', report)


if __name__ == '__main__':
    main()
