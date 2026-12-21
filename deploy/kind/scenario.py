"""Explicit single-purchase acceptance commands for an isolated, initially empty lab."""
import re
import sys

from identity import BROKER
from lab import INFRA, k, owned, require
from migrate import sql
from releases import command

BUYER = ('--trade.buyer=7', '--trade.key=kind-paid')
BASKET = '--trade.items=1:87:1,1:88:2,2:87:1'
PAY = '--trade.payment-key=first'
REFUND = ('--trade.shop=2', '--trade.refund-key=return-2')
GROUPS = {'trade-payment-results-v1': ('payment.results.v1', 2),
          'payment-notice-v1': ('trade.awaiting-payment.v1', 1)}


def trade(action, *args):
    return command('trade', action, *BUYER, *args)


def expect(service, query, value):
    actual = sql(service, query)
    require(actual == value, f'{service}: expected {value!r}, got {actual!r}')
    return actual


def consumer(*args):
    return k('-n', INFRA, 'exec', 'kafka-0', '--', '/opt/kafka/bin/kafka-consumer-groups.sh',
             '--bootstrap-server', BROKER, *args, timeout=80)


def offsets(pending=False):
    rows = []
    report = consumer('--describe', '--all-groups')
    ends = k('-n', INFRA, 'exec', 'kafka-0', '--', '/opt/kafka/bin/kafka-get-offsets.sh',
             '--bootstrap-server', BROKER, '--topic', 'payment.results.v1|trade.awaiting-payment.v1')
    for group, (topic, count) in GROUPS.items():
        if pending and topic == 'payment.results.v1':
            count = 1
        points = {}
        for line in ends.splitlines():
            name, partition, end = line.split(':')
            if name == topic:
                points[int(partition)] = int(end)
        require(set(points) == {0, 1, 2} and sum(points.values()) == count, 'Kafka event count')
        committed = {}
        for row in report.splitlines():
            fields = row.split()
            if fields[:2] == [group, topic]:
                partition, current, end = fields[2:5]
                require(current == end or (current == '-' and end == '0'), 'Kafka offset mismatch')
                committed[int(partition)] = int(end)
        require(all(committed.get(p, 0) == end for p, end in points.items()), 'Missing commit')
        rows.append((group, sorted(points.items()), sorted(committed.items())))
    print('Committed offsets = end offsets (empty partitions may be unassigned)', rows)
    return rows


def publish():
    command('payment', 'publish', '--payment.count=10')
    expect('payment', 'select count(*) from payment.outbox where sent_at is null', '0')
    require('payment-inbox=APPLIED' in trade('consume-results'), 'Expected new event')


def begin():
    expect('trade', 'select count(*) from trade.purchase', '0')
    expect('inventory', 'select count(*) from inventory', '0')
    sql('inventory', 'insert into inventory values (1,87,10,0),(1,88,5,0),(2,87,2,0),(3,87,9,0)')
    first = trade('submit', BASKET)
    purchase = sql('trade', 'select id from trade.purchase')
    for response in (first, trade('submit', BASKET)):
        require(f'purchase={purchase} result=AWAITING_PAYMENT' in response, 'Order replay mismatch')
    trade('publish')
    trade('consume')
    expect('trade', 'select count(*) from trade.notice', '1')
    response = trade('pay', PAY)
    attempt = sql('payment', 'select attempt_id from payment.attempts')
    for result in (response, trade('pay', PAY)):
        require(f'attempt={attempt} status=PENDING' in result, 'Payment replay mismatch')
    for action in ('paid', 'notify'):
        require('channel-result status=PAID' in command('channel', action, '--channel.attempt=' + attempt),
                'Payment simulator failed')
    publish()
    trade('advance')
    expect('trade', 'select total,fulfillment from trade.shop_order order by shop_id',
           '12000|READY\n7500|READY')
    expect('inventory', 'select available,reserved from inventory order by shop_id,sku_id',
           '9|0\n3|0\n1|0\n9|0')
    response = trade('refund', *REFUND)
    refund = sql('trade', 'select refund_id from trade.refund')
    require(f'refund={refund} status=PENDING' in response, 'Expected pending refund')
    require('status=REFUNDED' in command('channel', 'refunded', '--channel.attempt=' + refund),
            'Refund simulator failed')
    expect('payment', 'select refund_pending,refunded from payment.orders', '7500|0')
    expect('inventory', 'select count(*) from inventory_restock', '0')
    print('Paid', purchase, attempt, 'pending refund', refund, '7500 held, no restock')


def finish():
    refund = sql('trade', 'select refund_id from trade.refund')
    require('status=REFUNDED' in command('channel', 'refund-notify', '--channel.attempt=' + refund),
            'Refund notification failed')
    publish()
    trade('advance')
    verify()


def verify(check_offsets=offsets):
    purchase = sql('trade', 'select id from trade.purchase')
    require(re.fullmatch('[0-9a-f-]{36}', purchase), 'Expected exactly one purchase')
    attempt = sql('payment', 'select attempt_id from payment.attempts')
    expect('trade', 'select phase,paid_attempt_id from trade.purchase', 'PAID|' + attempt)
    expect('trade', 'select total,fulfillment from trade.shop_order order by shop_id',
           '12000|READY\n7500|REFUNDED')
    expect('trade', 'select count(*) from trade.payment_inbox', '2')
    expect('trade', 'select count(*) from trade.notice', '1')
    expect('trade', "select count(*) from trade.line where state='CONFIRMED'", '3')
    expect('payment', 'select purchase_id,amount,refund_pending,refunded,currency from payment.orders',
           purchase + '|19500|0|7500|JPY')
    expect('payment', 'select status from payment.attempts', 'PAID')
    expect('payment', 'select event_type from payment.outbox where sent_at is not null order by event_type',
           'PAID\nREFUNDED')
    expect('payment', 'select sku_id,quantity,subtotal from payment.refund_lines', '87|1|7500')
    expect('channel', 'select attempt_id,purchase_id,amount,currency,status from channel.payment_attempt',
           attempt + '|' + purchase + '|19500|JPY|PAID')
    refund = sql('trade', 'select refund_id from trade.refund')
    expect('channel', 'select refund_id,shop_id,amount,status from channel.refunds', refund + '|2|7500|REFUNDED')
    expect('channel', 'select (select sum(amount) from channel.payment_attempt) - '
           '(select sum(amount) from channel.refunds)', '12000')
    line = sql('trade', "select refund_line_id,reservation_id,quantity from trade.refund_line where state='RESTOCKED'")
    require(re.fullmatch(r'[0-9a-f-]{36}\|[0-9a-f-]{36}\|1', line), 'Restock identity')
    expect('inventory', 'select refund_line_id,reservation_id,quantity from inventory_restock', line)
    expect('inventory', 'select shop_id,sku_id,quantity from inventory_restock join inventory_reservation '
           'using(reservation_id,quantity)', '2|87|1')
    expect('inventory', "select count(*) from inventory_reservation where status='CONFIRMED'", '3')
    balance = expect('inventory', 'select available,reserved from inventory order by shop_id,sku_id',
                     '9|0\n3|0\n2|0\n9|0')
    print(purchase, attempt, refund, 'JPY 19500 - 7500 = 12000 A READY B REFUNDED',
          line, balance.splitlines())
    check_offsets()


def replay():
    require('status=REFUNDED' in trade('refund', *REFUND), 'Refund replay failed')
    for group, (topic, count) in GROUPS.items():
        consumer('--group', group, '--reset-offsets', '--topic', topic, '--to-earliest', '--execute')
        output = trade('consume' if count == 1 else 'consume-results', f'--trade.count={count}')
        marker = 'notice-result=' if count == 1 else 'payment-inbox='
        require(output.count(marker + 'DUPLICATE') == count, 'Expected only duplicate events')
        print(topic, 'duplicates', count)
    trade('advance')
    verify()


if __name__ == '__main__':
    owned()
    for action in sys.argv[1:]:
        {'begin': begin, 'finish': finish, 'replay': replay, 'verify': verify}[action]()
