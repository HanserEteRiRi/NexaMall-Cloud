"""Replay the C.7 crash. Observe committed offsets and a still-pending restock simultaneously."""
from contextlib import contextmanager
import time

from lab import APPS, get, k, wait_for, require
from migrate import sql
from network import OBSERVE
from scenario import offsets, expect
import takeover


def check_clock(t):
    require(t['paid_outbox_ms'] <= t['refund_outbox_ms'] <= t['stock_visible_by_ms'] <=
            t['kill_start_ms'] <= t['killed_by_ms'] <= t['lag_zero_ms'] < t['expires_ms'] <=
            t['claimed_ms'] <= t['finished_ms'], 'Unexpected timeline')
    require(t['observed_kill_to_finish_ms'] == t['remaining_at_observation_ms'] +
            t['expired_to_claim_ms'] + t['claim_to_finish_ms'], 'Lease decomposition mismatch')


def check_alerts(alerts):
    rows = [a for a in alerts if a['name'] == 'RestockStalled']
    require([a['status'] for a in rows] == ['firing', 'resolved'] and
            rows[0]['fingerprint'] == rows[1]['fingerprint'] and
            rows[0]['received_ms'] < rows[1]['received_ms'], 'Expected one notification and recovery')


def replay(post, control, report):
    t = report['timeline'] = {}
    active = takeover.workers()
    require(len(active) == 2, 'Expected two workers')
    for name in active:
        k('-n', APPS, 'exec', name, '--', 'touch', takeover.MARKER)

    @contextmanager
    def outage():
        # Outside the failure window for stock recovery. Keep Prometheus and the broker online.
        time.sleep(3)
        k('-n', OBSERVE, 'scale', 'deployment/collector', '--replicas=0')
        try:
            wait_for(lambda: not get('pods', OBSERVE, '-l', 'app=collector')['items'], 'Collector still running')
            t['collector_down_ms'] = int(sql('trade', 'SELECT ' + takeover.CLOCK))
            yield
            t['paid_confirmed_by_ms'] = int(sql('trade', 'SELECT ' + takeover.CLOCK))
            require(not get('pods', OBSERVE, '-l', 'app=collector')['items'], 'Outage ended early')
        finally:
            k('-n', OBSERVE, 'scale', 'deployment/collector', '--replicas=1')
            k('-n', OBSERVE, 'rollout', 'status', 'deployment/collector', '--timeout=90s')
        t['collector_back_ms'] = int(sql('trade', 'SELECT ' + takeover.CLOCK))
        report['control_alerts'] = control('/alerts')
        require(not report['control_alerts'], 'Unexpected alert in normal payment phase')

    purchase = takeover.transact(post, outage)
    crash = takeover.interrupt(active, t)
    report['offsets_while_pending'] = offsets()
    expect('trade', 'SELECT state FROM trade.refund_line', 'PENDING')
    t['lag_zero_ms'] = int(sql('trade', 'SELECT ' + takeover.CLOCK))
    t['paid_outbox_ms'], t['refund_outbox_ms'] = map(int, sql('payment', """
        SELECT floor(extract(epoch FROM created_at)*1000) FROM payment.outbox ORDER BY created_at
        """).splitlines())
    takeover.observe(purchase, crash, active, t)
    check_clock(t)
    wait_for(lambda: any(a['name'] == 'RestockStalled' and a['status'] == 'resolved'
                         for a in control('/alerts')), 'Recovery notification missing', 75)
    time.sleep(6)
    report['alerts'] = control('/alerts')
    check_alerts(report['alerts'])
    print('Timeline', t, 'alerts', report['alerts'], flush=True)
    return purchase


def correlate(report):
    t = report['timeline']
    events = report['events']
    for instance, generation, event in [(t['victim'], t['generation'], 'restock.request'),
                                         (t['successor_pod'], t['new_generation'], 'restock.finished')]:
        require(any(e['event'] == event and e['nm_instance'] == instance
                    and e['generation'] == str(generation) and e['refund_line_id'] == t['stock_line'].split('|')[0]
                    for e in events), 'Missing correlated ' + event + ' log')
