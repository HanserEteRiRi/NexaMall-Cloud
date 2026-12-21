"""Replay only the two settled D.6 events. Refuse retries of partial rounds."""
import base64
import json
from pathlib import Path
import re
import sys
import tempfile

import broker
from identity import BROKER
from lab import INFRA, get, k, owned, preflight, require, run, wait_for
from migrate import sql
from scenario import consumer

TOPIC = 'payment.results.v1'
GROUP = 'trade-payment-results-v1'
PARTITIONS = range(3)
EACH = 12000


def _points(report, ends=None):
    committed = {}
    latest = {}
    for row in report.splitlines():
        fields = row.split()
        if fields[:2] != [GROUP, TOPIC]:
            continue
        partition, point, end = fields[2:5]
        p = int(partition)
        require(p in PARTITIONS and p not in latest and end.isdecimal(), 'Unexpected Kafka group row')
        latest[p] = int(end)
        committed[p] = 0 if point == '-' else int(point)
        require(0 <= committed[p] <= latest[p], 'Invalid committed offset')
    if ends is not None:
        actual = {}
        for row in ends.splitlines():
            topic, partition, end = row.split(':')
            p = int(partition)
            require(topic == TOPIC and p in PARTITIONS and p not in actual, 'Unexpected Kafka partition')
            actual[p] = int(end)
        require(set(actual) == set(PARTITIONS), 'Missing Kafka partition')
        for p in PARTITIONS:
            if p not in latest:
                require(actual[p] == 0, 'Missing nonempty partition in group description')
                latest[p] = committed[p] = 0
    require(set(latest) == set(PARTITIONS), 'Missing Kafka group offsets')
    lag = [latest[p] - committed[p] for p in PARTITIONS]
    return dict(end=[latest[p] for p in PARTITIONS], committed=[committed[p] for p in PARTITIONS],
                lag=lag, total_lag=sum(lag))


def offsets():
    owned()
    report = consumer('--describe', '--group', GROUP)
    # A group with no live member can omit untouched, empty partitions.
    rows = [row for row in report.splitlines() if row.split()[:2] == [GROUP, TOPIC]]
    ends = None
    if len(rows) < 3:
        ends = k('-n', INFRA, 'exec', 'kafka-0', '--', '/opt/kafka/bin/kafka-get-offsets.sh',
                 '--bootstrap-server', BROKER, '--topic', TOPIC, timeout=40)
    return _points(report, ends)


def _seeds():
    # No protobuf reconstruction. The accepted inbox stores the original payload bytes.
    inbox = sql('trade', """
        SELECT i.event_id,i.purchase_id,encode(sha256(convert_to(i.purchase_id::text,'UTF8') || i.payload),'hex')
        FROM trade.payment_inbox i JOIN trade.purchase p ON p.id=i.purchase_id
        WHERE p.phase='PAID' AND p.total=19500 AND p.currency='JPY'
          AND (SELECT count(*) FROM trade.purchase)=1 AND (SELECT count(*) FROM trade.payment_inbox)=2
          AND (SELECT count(*) FROM trade.refund_line WHERE state='RESTOCKED')=1
          AND NOT EXISTS (SELECT FROM trade.isolated WHERE topic='payment.results.v1')
        """)
    results = sql('payment', """
        SELECT e.event_id,e.purchase_id,e.event_type
        FROM payment.outbox e JOIN payment.orders o USING(purchase_id)
        WHERE o.status='PAID' AND o.amount=19500 AND o.refunded=7500 AND o.refund_pending=0
          AND e.attempt_id=o.current_attempt AND e.sent_at IS NOT NULL AND e.currency='JPY'
          AND (SELECT count(*) FROM payment.outbox)=2 AND (SELECT count(*) FROM payment.orders)=1
          AND ((e.event_type='PAID' AND e.amount=19500) OR
               (e.event_type='REFUNDED' AND e.amount=7500 AND e.shop_id=2))
        ORDER BY e.event_type
        """)
    hashes = {}
    for row in inbox.splitlines():
        event, purchase, digest = row.split('|')
        require(re.fullmatch('[0-9a-f]{64}', digest), 'Invalid event digest')
        hashes[event, purchase] = digest
    records = [row.split('|') for row in results.splitlines()]
    require(len(hashes) == 2 and len(set(hashes.values())) == 2 and
            [row[2] for row in records] == ['PAID', 'REFUNDED'] and
            {(event, purchase) for event, purchase, _ in records} == set(hashes) and
            len({purchase for _, purchase in hashes}) == 1, 'Expected one settled order and two accepted results')
    return [hashes[event, purchase] for event, purchase, _ in records]


def _compile():
    jar = Path.home() / '.m2/repository/org/apache/kafka/kafka-clients/4.2.2/kafka-clients-4.2.2.jar'
    require(jar.is_file(), 'Missing local Kafka 4.2.2 dependency')
    with tempfile.TemporaryDirectory() as tmp:
        run('javac', '--release', '17', '-cp', str(jar), '-d', tmp, str(Path(__file__).with_name('Replay.java')))
        return base64.b64encode((Path(tmp) / 'Replay.class').read_bytes()).decode('ascii')


def _pod(config, number, hashes):
    template = broker.template('topics', '', 96, 256)
    spec = template['spec']
    spec.update(restartPolicy='Never', activeDeadlineSeconds=150, enableServiceLinks=False,
                terminationGracePeriodSeconds=5)
    spec['volumes'][0]['emptyDir']['sizeLimit'] = '32Mi'
    spec['volumes'].append(dict(name='code', configMap=dict(name=config)))
    container = spec['containers'][0]
    container['resources']['limits']['cpu'] = '1'
    container['command'] = ['java', '-XX:ActiveProcessorCount=2', '-Xmx96m',
                            '-cp', '/runner:/opt/kafka/libs/*', 'Replay', str(number), *hashes]
    container['volumeMounts'].append(dict(name='code', mountPath='/runner', readOnly=True))
    template.update(apiVersion='v1', kind='Pod')
    template['metadata'].update(generateName='nm-replay-', namespace=INFRA)
    return template


def _create(manifest):
    return k('-n', INFRA, 'create', '-f', '-', '-o', 'name', data=json.dumps(manifest))


def _produce(number, hashes):
    config = _create(dict(apiVersion='v1', kind='ConfigMap',
                          metadata=dict(generateName='nm-replay-', namespace=INFRA),
                          binaryData={'Replay.class': _compile()}))
    try:
        pod = _create(_pod(config.split('/')[-1], number, hashes))
        try:
            def finished():
                return get(pod, INFRA)['status'].get('phase') in ('Succeeded', 'Failed')
            wait_for(finished, 'Kafka replay timed out', 165)
            log = k('-n', INFRA, 'logs', pod)
            require(get(pod, INFRA)['status']['phase'] == 'Succeeded', 'Replay failed, do not retry this lab')
            lines = [line[7:] for line in log.splitlines() if line.startswith('REPLAY ')]
            require(len(lines) == 1, 'Expected one producer result')
            return json.loads(lines[0])
        finally:
            k('-n', INFRA, 'delete', pod, '--ignore-not-found', '--timeout=30s')
    finally:
        k('-n', INFRA, 'delete', config, '--ignore-not-found', '--timeout=30s')


def publish(round_number):
    require(type(round_number) is int and round_number in (1, 2), 'Expected round 1 or 2')
    preflight()
    points = offsets()
    base = EACH * (round_number - 1)
    before = points['end']
    require(points['total_lag'] == 0 and sorted(before) == [base, base, base + 2],
            'Unexpected initial offsets or outstanding lag')
    report = _produce(round_number, _seeds())
    require(report['round'] == round_number and report['before'] == before and
            report['end'] == [n + EACH for n in before] and report['sent'] == 3 * EACH and
            report['per_partition'] == [EACH] * 3 and report['elapsed_ms'] >= 0,
            'Unexpected replay summary')
    return report


if __name__ == '__main__':
    print(json.dumps(publish(int(sys.argv[1])) if len(sys.argv) == 2 else offsets()))
