"""Serial E delivery rounds in an empty lab. Only the initial stock fixture writes SQL."""
from collections import Counter
import json
import re
import time

from identity import BROKER
from lab import INFRA, k, require, wait_for
from migrate import sql
from scenario import GROUPS, consumer


def stock(total, completed):
    require(type(total) is int and type(completed) is int and total > 0 and 0 <= completed <= total,
            'Invalid settlement round')
    remaining = total - completed
    return [[1, 87, 9 + remaining, 0], [1, 88, 3 + 2 * remaining, 0], [2, 87, 2, 0], [3, 87, 9, 0]]


def seed(total):
    rows = stock(total, 0)
    for service, table in [('trade', 'trade.purchase'), ('inventory', 'inventory'),
                           ('payment', 'payment.orders'), ('channel', 'channel.payment_attempt')]:
        require(sql(service, 'SELECT count(*) FROM ' + table) == '0', 'Nonempty ' + table)
    sql('inventory', 'INSERT INTO inventory (shop_id,sku_id,available,reserved) VALUES ' +
        ','.join(str(tuple(row)) for row in rows))
    return rows


def partitions(index, report, ends):
    result = {}
    for group, (topic, count) in GROUPS.items():
        latest, commits = {}, {}
        for row in ends.splitlines():
            name, p, end = row.split(':')
            if name == topic:
                require(int(p) not in latest, 'Repeated Kafka partition')
                latest[int(p)] = int(end)
        require(set(latest) == {0, 1, 2} and min(latest.values()) >= 0, 'Missing or invalid partition')
        for row in report.splitlines():
            fields = row.split()
            if fields[:2] == [group, topic]:
                p, current, end = fields[2:5]
                require(int(p) not in commits and latest.get(int(p)) == int(end), 'Kafka snapshots differ')
                commits[int(p)] = 0 if current == '-' else int(current)
        end = [latest[p] for p in range(3)]
        committed = [commits.get(p, 0) for p in range(3)]
        require(committed == end and sum(end) >= index * count, 'Kafka lag or missing events')
        # Extra records are not additional effects. Check actual event IDs against both inboxes below.
        result[group] = dict(topic=topic, end=end, committed=committed, extra=sum(end) - index * count)
    return result


def offsets(index):
    report = consumer('--describe', '--all-groups')
    ends = k('-n', INFRA, 'exec', 'kafka-0', '--', '/opt/kafka/bin/kafka-get-offsets.sh',
             '--bootstrap-server', BROKER, '--topic', 'payment.results.v1|trade.awaiting-payment.v1',
             timeout=40)
    return partitions(index, report, ends)


# One psql call per database. Only select business evidence, never payloads, credentials or customer data.
FIELDS = {
    'trade': {
        'purchase': 'submit_key,id,paid_attempt_id,buyer_id,total,currency,phase',
        'shop_order': 'purchase_id,shop_id,total,fulfillment',
        'line': 'purchase_id,shop_id,sku_id,quantity,state,reservation_id',
        'refund': 'purchase_id,attempt_id,refund_id,shop_id,amount,currency,status,refund_key,check_state',
        'refund_line': 'refund_id,reservation_id,sku_id,quantity,subtotal,state,refund_line_id',
        'outbox': 'purchase_id,event_id',
        'notice': 'purchase_id,event_id',
        'inbox': 'purchase_id,event_id',
        'payment_inbox': 'purchase_id,event_id',
        'isolated': 'topic',
    },
    'payment': {
        'orders': 'purchase_id,current_attempt,amount,currency,status,refund_pending,refunded',
        'attempts': 'purchase_id,attempt_id,status,request_key',
        'shop_limits': 'purchase_id,shop_id,amount,refund_pending,refunded',
        'refunds': 'purchase_id,attempt_id,refund_id,shop_id,amount,currency,status',
        'refund_lines': 'refund_id,reservation_id,sku_id,quantity,subtotal',
        'outbox': 'purchase_id,attempt_id,event_type,amount,refund_id,shop_id,sent_at IS NOT NULL,event_id',
    },
    'inventory': {
        'inventory': 'shop_id,sku_id,available,reserved',
        'inventory_reservation': 'reservation_id,shop_id,sku_id,quantity,status',
        'inventory_restock': 'refund_line_id,reservation_id,quantity',
    },
    'channel': {
        'payment_attempt': 'purchase_id,attempt_id,amount,currency,status',
        'refunds': 'purchase_id,attempt_id,refund_id,shop_id,amount,currency,status',
    },
}


def snapshot():
    records = {}
    for service, tables in FIELDS.items():
        schema = 'public' if service == 'inventory' else service
        statement = ';\n'.join(f"SELECT json_build_array('{table}',{cols}) FROM {schema}.{table}"
                               for table, cols in tables.items())
        rows = records[service] = {table: [] for table in tables}
        for line in sql(service, statement).splitlines():
            table, *values = json.loads(line)
            rows[table].append(values)
    return records


def audit(records, total, index):
    """Compare entire multisets including previous rounds. No inner join can hide an extra effect."""
    trade, payment = records['trade'], records['payment']
    expected = {service: {name: [] for name in tables} for service, tables in FIELDS.items()}
    t, p, inv, channel = (expected[s] for s in ('trade', 'payment', 'inventory', 'channel'))
    inv['inventory'] = stock(total, index)
    purchases = sorted(trade['purchase'], key=lambda row: row[0])
    require(len(purchases) == index, 'Wrong purchase count')
    for i, (key, purchase, attempt, *_) in enumerate(purchases, 1):
        require(key == f'e-{i:04}', 'Wrong submit key sequence')
        t['purchase'].append([key, purchase, attempt, 7, 19500, 'JPY', 'PAID'])
        t['shop_order'].extend([[purchase, 1, 12000, 'READY'], [purchase, 2, 7500, 'REFUNDED']])
        p['orders'].append([purchase, attempt, 19500, 'JPY', 'PAID', 0, 7500])
        p['attempts'].append([purchase, attempt, 'PAID', 'pay-' + key])
        p['shop_limits'].extend([[purchase, 1, 12000, 0, 0], [purchase, 2, 7500, 0, 7500]])
        channel['payment_attempt'].append([purchase, attempt, 19500, 'JPY', 'PAID'])
        for shop, sku, quantity in [(1, 87, 1), (1, 88, 2), (2, 87, 1)]:
            reservation, = [row[-1] for row in trade['line'] if row[:3] == [purchase, shop, sku]]
            t['line'].append([purchase, shop, sku, quantity, 'CONFIRMED', reservation])
            inv['inventory_reservation'].append([reservation, shop, sku, quantity, 'CONFIRMED'])
            if shop == 2:
                original = reservation
        refund, = [row[2] for row in trade['refund'] if row[0] == purchase]
        line, = [row[-1] for row in trade['refund_line'] if row[0] == refund]
        amount = [purchase, attempt, refund, 2, 7500, 'JPY', 'REFUNDED']
        detail = [refund, original, 87, 1, 7500]
        t['refund'].append([*amount, 'refund-' + key, 'RESOLVED'])
        t['refund_line'].append([*detail, 'RESTOCKED', line])
        p['refunds'].append(amount)
        channel['refunds'].append(amount)
        p['refund_lines'].append(detail)
        inv['inventory_restock'].append([line, original, 1])
        notice, = [row for row in trade['outbox'] if row[0] == purchase]
        for table in ('outbox', 'notice', 'inbox'):
            t[table].append(notice)
        for kind, value, ref, shop in [('PAID', 19500, None, None), ('REFUNDED', 7500, refund, 2)]:
            event, = [row[-1] for row in payment['outbox'] if row[0] == purchase and row[2] == kind]
            p['outbox'].append([purchase, attempt, kind, value, ref, shop, True, event])
            t['payment_inbox'].append([purchase, event])

    for service, tables in expected.items():
        for table, want in tables.items():
            actual = records[service][table]
            require(Counter(map(tuple, actual)) == Counter(map(tuple, want)),
                    f'{service}.{table}: expected {want}, got {actual}')
    paid = sum(r[2] for r in records['channel']['payment_attempt'])
    refunded = sum(r[4] for r in records['channel']['refunds'])
    return dict(orders=index, paid=paid, refunded=refunded, pending=sum(r[5] for r in payment['orders']),
                net=paid-refunded, notices=len(trade['notice']), remaining_rounds=total-index,
                stock=inv['inventory'], confirmed_units=sum(r[3] for r in trade['line']),
                restocked_units=sum(r[3] for r in trade['refund_line']))


def now():
    return time.time_ns() // 1_000_000


class Order:
    """Call individual stages for fault injection or run() for a normal control."""

    def __init__(self, index, total, post, command):
        stock(total, index)
        require(1 <= index <= 9999, 'Invalid order index')
        self.index, self.total = index, total
        self.post, self.command = post, command
        self.key = f'e-{index:04}'
        self.buyer = dict(buyer=7, key=self.key)
        self.purchase = self.attempt = self.refund_id = None
        self.times = {}

    def request(self, path, **fields):
        entries = self.times.setdefault(path, [])
        entry = dict(start_ms=now())
        entries.append(entry)
        try:
            reply = self.post('/' + path, {**self.buyer, **fields})
            entry['reply'] = reply
            return reply
        finally:
            entry['end_ms'] = now()

    def submit(self):
        response = self.request('submit', items='1:87:1,1:88:2,2:87:1')
        match = re.fullmatch(r'purchase=([0-9a-f-]{36}) status=AWAITING_PAYMENT', response)
        require(match and self.purchase in (None, match[1]), 'Submission mismatch ' + response)
        self.purchase = match[1]
        return self.purchase

    def pay(self):
        reply = self.request('pay', **{'payment-key': 'pay-' + self.key})
        match = re.fullmatch(rf'payment-result purchase={self.purchase} attempt=([0-9a-f-]{{36}}) status=PENDING', reply)
        require(match and self.attempt in (None, match[1]), 'Payment mismatch ' + reply)
        self.attempt = match[1]
        return self.attempt

    def simulate(self, action, operation, status):
        self.times[action + '_start_ms'] = now()
        reply = self.command('channel', action, '--channel.attempt=' + operation)
        self.times[action + '_end_ms'] = now()
        require('channel-result status=' + status in reply, action + ' failed')

    def paid(self):
        self.simulate('paid', self.attempt, 'PAID')

    def notify(self):
        self.simulate('notify', self.attempt, 'PAID')

    def confirmed(self, seconds=120):
        wait_for(lambda: sql('trade', "SELECT count(*) FROM trade.shop_order WHERE fulfillment='READY' "
                             f"AND purchase_id='{self.purchase}'") == '2', 'Confirmation timeout', seconds)
        self.times['confirmed_by_ms'] = now()

    def refund(self):
        reply = self.request('refund', shop=2, **{'refund-key': 'refund-' + self.key})
        match = re.fullmatch(r'refund-result refund=([0-9a-f-]{36}) status=PENDING', reply)
        require(match and self.refund_id in (None, match[1]), 'Refund mismatch ' + reply)
        self.refund_id = match[1]
        require(sql('payment', 'SELECT amount,refund_pending,refunded FROM payment.orders '
                    f"WHERE purchase_id='{self.purchase}'") == '19500|7500|0', 'Missing pending refund')
        return self.refund_id

    def refunded(self):
        # Deliberately omit refund-notify. The resident worker must discover the result.
        self.simulate('refunded', self.refund_id, 'REFUNDED')

    def settled(self, seconds=120):
        wait_for(lambda: sql('trade', 'SELECT state FROM trade.refund_line '
                             f"WHERE refund_id='{self.refund_id}'") == 'RESTOCKED', 'Restock timeout', seconds)
        self.times['restocked_by_ms'] = now()

    def verify(self):
        points = offsets(self.index)
        records = snapshot()
        summary = audit(records, self.total, self.index)
        require([self.key, self.purchase, self.attempt] in [r[:3] for r in records['trade']['purchase']] and
                [self.purchase, self.attempt, self.refund_id] in [r[:3] for r in records['trade']['refund']],
                'API and ledger identities differ')
        self.times['verified_by_ms'] = now()
        return dict(purchase=self.purchase, attempt=self.attempt, refund=self.refund_id,
                    times=self.times, totals=summary, offsets=points, records=records)

    def run(self):
        self.submit()
        self.submit()
        self.pay()
        self.paid()
        self.notify()
        self.confirmed()
        self.refund()
        self.refunded()
        self.settled()
        return self.verify()
