"""Prove replacement on the original local PV while explicit commands are idle."""
import sys

from lab import APPS, INFRA, get, k, owned, require
from migrate import sql
from releases import SERVERS, audit, server
from scenario import offsets, verify


def snapshot(pending):
    data = {}
    queries = {
        'trade': ['select id,phase,paid_attempt_id,total from trade.purchase',
                  'select shop_id,total,fulfillment from trade.shop_order order by shop_id',
                  'select refund_id,status,amount from trade.refund',
                  'select refund_line_id,state from trade.refund_line',
                  'select event_id from trade.payment_inbox order by event_id'],
        'inventory': ['select * from inventory order by shop_id,sku_id',
                      'select reservation_id,status from inventory_reservation order by reservation_id',
                      'select * from inventory_restock'],
        'payment': ['select amount,refund_pending,refunded from payment.orders',
                    'select event_id,event_type,sent_at is not null from payment.outbox order by event_id'],
        'channel': ['select purchase_id,amount,status from channel.payment_attempt',
                    'select refund_id,amount,status from channel.refunds'],
    }
    for service, statements in queries.items():
        data[service] = [sql(service, query) for query in statements]
    require(data['payment'][0] == ('19500|7500|0' if pending else '19500|0|7500'),
            'Wrong payment checkpoint')
    data['pg'] = sql('postgres', 'select system_identifier from pg_control_system()')
    data['kraft'] = k('-n', INFRA, 'exec', 'kafka-0', '--', 'grep', 'cluster.id=',
                      '/data/kraft/meta.properties')
    data['offsets'] = offsets(pending)
    print(data, flush=True)
    return data


def current(name):
    pod = get('pod/' + name + '-0', INFRA)
    pvc = get('pvc/data-' + name + '-0', INFRA)
    require(pvc['status']['phase'] == 'Bound' and any(
        v.get('persistentVolumeClaim', {}).get('claimName') == pvc['metadata']['name']
        for v in pod['spec']['volumes']), 'Unexpected volume')
    return (pod['metadata']['uid'], pvc['metadata']['uid'], pvc['spec']['volumeName'],
            pod['spec']['nodeName'])


def recover(pending):
    before = snapshot(pending)
    for service in ('postgres', 'kafka'):
        old = current(service)
        print(service, 'before', old, flush=True)
        k('-n', INFRA, 'delete', 'pod/' + service + '-0', '--timeout=120s')
        k('-n', INFRA, 'rollout', 'status', 'sts/' + service, '--timeout=180s')
        k('-n', INFRA, 'wait', '--for=condition=Ready', 'pod/' + service + '-0', '--timeout=150s')
        new = current(service)
        print(service, 'after', new, flush=True)
        require(old[0] != new[0] and old[1:] == new[1:], 'Pod or PVC mismatch')
        require(snapshot(pending) == before, 'Data changed across ' + service + ' replacement')
    for service in SERVERS:
        old = server(service)['metadata']
        k('-n', APPS, 'delete', 'pod/' + old['name'], '--timeout=90s')
        k('-n', APPS, 'rollout', 'status', 'deploy/' + service, '--timeout=150s')
        new = server(service)
        require(old['uid'] != new['metadata']['uid'] and new['status']['containerStatuses'][0]['ready'],
                service + ' not replaced or not ready')
        print(service, old['uid'], '->', new['metadata']['uid'], 'ready', flush=True)
    audit()
    if not pending:
        verify()


if __name__ == '__main__':
    owned()
    require(sys.argv[1:] in (['pending'], ['complete']), 'Specify pending or complete')
    recover(sys.argv[1] == 'pending')
