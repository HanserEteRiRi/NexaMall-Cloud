"""E.5.3. Stop only the owned Kafka StatefulSet. Never mutate application rows or offsets."""
import re

from lab import APPS, INFRA, get, k, owned, require, wait_for
from migrate import sql
from recover import current
from settlement import now


def topology():
    stateful = get('sts/kafka', INFRA)
    retention = stateful['spec'].get('persistentVolumeClaimRetentionPolicy', {})
    require(stateful['spec']['replicas'] == 1 and stateful['status'].get('readyReplicas') == 1
            and retention.get('whenScaled', 'Retain') == 'Retain', 'Expected one ready, persistent Kafka')
    pod, claim, volume, node = current('kafka')
    require(node in owned(), 'Unexpected Kafka node')
    return dict(pod_uid=pod, claim_uid=claim, volume=volume, node=node,
                kraft=k('-n', INFRA, 'exec', 'kafka-0', '--', 'grep', 'cluster.id=',
                        '/data/kraft/meta.properties'))


def workers(service):
    pods = get('pods', APPS, '-l', f'app={service},role=worker')['items']
    return [pod['metadata']['name'] for pod in pods if not pod['metadata'].get('deletionTimestamp')
            and any(c.get('ready') for c in pod['status'].get('containerStatuses', []))]


def logs(name):
    return k('-n', APPS, 'logs', name, private=True, timeout=15)


def event(purchase):
    row = sql('payment', f"""
        SELECT event_id, generation, sent_at IS NOT NULL,
               floor(extract(epoch FROM created_at)*1000),
               floor(extract(epoch FROM clock_timestamp())*1000),
               floor(extract(epoch FROM lease_until)*1000),
               floor(extract(epoch FROM sent_at)*1000)
        FROM payment.outbox WHERE purchase_id='{purchase}' AND event_type='PAID'
        """)
    identity, generation, sent, created, observed, expires, written = row.split('|')
    return dict(event_id=identity, generation=int(generation), sent=sent == 't', created_ms=int(created),
                observed_ms=int(observed), lease_until_ms=int(expires) if expires else None,
                sent_ms=int(written) if written else None)


def stopped():
    return not get('pods', INFRA, '-l', 'app=kafka')['items']


def disconnect(o, evidence):
    before = evidence['before'] = topology()
    t = evidence['timeline']
    t['scale_down_ms'] = now()
    try:
        k('-n', INFRA, 'scale', 'sts/kafka', '--current-replicas=1', '--replicas=0')
        wait_for(stopped, 'Kafka still running', 90)
        t['broker_absent_by_ms'] = now()
        o.notify()
        first = evidence['initial'] = event(o.purchase)
        require(not first['sent'], 'Published before restart')
        wait_for(lambda: event(o.purchase)['generation'] >= 2, 'Payment publisher did not retry', 80)
        retry = evidence['retry'] = event(o.purchase)
        require(stopped() and retry['event_id'] == first['event_id'] and not retry['sent'],
                'Expected same pending result throughout outage')
        t['retry_observed_ms'] = now()
        evidence['oldest_pending_ms'] = retry['observed_ms'] - retry['created_ms']
        evidence['pending'] = int(sql('payment', 'SELECT count(*) FROM payment.outbox WHERE sent_at IS NULL'))
        evidence['trade_during_outage'] = sql('trade', f"""
            SELECT phase,(SELECT count(*) FROM trade.payment_inbox WHERE purchase_id=p.id),
                   (SELECT count(*) FROM trade.line WHERE purchase_id=p.id AND state='RESERVED'),
                   (SELECT sum(quantity) FROM trade.line WHERE purchase_id=p.id AND state='RESERVED')
            FROM trade.purchase p WHERE id='{o.purchase}'
            """)
        require(evidence['pending'] == 1 and evidence['trade_during_outage'] == 'AWAITING_PAYMENT|0|3|4',
                'Unexpected business progress during outage')
    finally:
        t['scale_up_ms'] = now()
        k('-n', INFRA, 'scale', 'sts/kafka', '--replicas=1')
        k('-n', INFRA, 'rollout', 'status', 'sts/kafka', '--timeout=210s')
        t['broker_ready_by_ms'] = now()
    after = evidence['after'] = topology()
    require(after['pod_uid'] != before['pod_uid'] and {**before, 'pod_uid': after['pod_uid']} == after,
            'Broker did not recover on the original storage')


def acknowledged(text, identity):
    matches = re.findall(rf'payment-ack event_id={re.escape(identity)} partition=(\d+) offset=(\d+)', text)
    require(len(matches) == 1, 'Expected a single acknowledgement per publisher')
    return [int(v) for v in matches[0]]


def receipts(text, purchase):
    return [[kind, int(p), int(offset)] for kind, p, offset in re.findall(
        rf'payment-inbox=(\w+) purchase={re.escape(purchase)} partition=(\d+) offset=(\d+)', text)]


def check(evidence):
    attempt, retry, paused, sent = [evidence[key] for key in ('initial', 'retry', 'paused', 'sent')]
    require(len({row['event_id'] for row in (attempt, retry, paused, sent)}) == 1 and
            not any(row['sent'] for row in (attempt, retry, paused)) and sent['sent'] and
            2 <= retry['generation'] <= paused['generation'] < sent['generation'] and
            paused['observed_ms'] < paused['lease_until_ms'] <= sent['sent_ms'],
            'Expected retry after natural lease expiry for the same event')
    first, second = evidence['ack'], evidence['redelivery']
    require(first[0] == second[0] and first[1] < second[1] and
            ['APPLIED', *first] in evidence['receipts'] and ['DUPLICATE', *second] in evidence['receipts'],
            'Duplicate delivery not linked to original partition, offset and purchase')


def run(o, set_pause):
    owned()
    t = {}
    evidence = dict(timeline=t)
    try:
        set_pause('ack')
        publisher, = workers('payment')
        evidence['publisher'] = publisher
        o.submit()
        o.pay()
        o.paid()
        wait_for(lambda: sql('trade', f"SELECT count(*) FROM trade.notice WHERE purchase_id='{o.purchase}'") == '1',
                 'Awaiting-payment notice missing', 60)
        disconnect(o, evidence)
        # Force the ambiguous ACK window once, even if the short outage itself produced no duplicate.
        wait_for(lambda: 'local-checkpoint=ack' in logs(publisher), 'Missing ACK checkpoint', 100)
        t['ack_observed_ms'] = now()
        paused = evidence['paused'] = event(o.purchase)
        output = logs(publisher)
        evidence['ack'] = acknowledged(output, paused['event_id'])
        evidence['publish_generations'] = list(map(int, re.findall(
            rf"payment-publish event_id={paused['event_id']} purchase={o.purchase} generation=(\d+)", output)))
        require({1, 2}.issubset(evidence['publish_generations']) and not paused['sent'],
                'Expected repeated attempts with no ACK writeback')
    finally:
        t['restore_worker_ms'] = now()
        set_pause('')
        t['worker_ready_by_ms'] = now()

    successor, = workers('payment')
    require(successor != publisher, 'Publisher not replaced')
    evidence['successor'] = successor
    o.confirmed()
    wait_for(lambda: event(o.purchase)['sent'], 'Redelivery not recorded', 150)
    evidence['sent'] = event(o.purchase)
    evidence['redelivery'] = acknowledged(logs(successor), paused['event_id'])

    def consumed():
        evidence['receipts'] = [item for name in workers('trade') for item in receipts(logs(name), o.purchase)]
        return ['DUPLICATE', *evidence['redelivery']] in evidence['receipts']

    wait_for(consumed, 'Missing duplicate receipt', 90)
    t['duplicate_by_ms'] = now()
    check(evidence)
    o.refund()
    o.refunded()
    o.settled()
    report = o.verify()
    require(report['offsets']['trade-payment-results-v1']['extra'] >= 1, 'Duplicate missing in topic')
    return dict(report, outage=evidence)
