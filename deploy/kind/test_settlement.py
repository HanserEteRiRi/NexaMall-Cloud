"""Offline controls for delivery and failover ledger evidence."""
import json
import os
import unittest
from unittest.mock import Mock, patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import settlement as s


def sample(n=2):
    db = {name: {table: [] for table in tables} for name, tables in s.FIELDS.items()}
    t, p, stock, channel = (db[name] for name in ('trade', 'payment', 'inventory', 'channel'))
    stock['inventory'] = [[1, 87, 9, 0], [1, 88, 3, 0], [2, 87, 2, 0], [3, 87, 9, 0]]
    for i in range(1, n + 1):
        key = f'e-{i:04}'
        order, attempt, refund, line, a, b, c, notice, paid, returned = [
            f'{10*i+j:036}' for j in range(10)]
        t['purchase'].append([key, order, attempt, 7, 19500, 'JPY', 'PAID'])
        t['shop_order'].extend([[order, 2, 7500, 'REFUNDED'], [order, 1, 12000, 'READY']])
        for shop, sku, qty, hold in [(1, 87, 1, a), (1, 88, 2, b), (2, 87, 1, c)]:
            t['line'].append([order, shop, sku, qty, 'CONFIRMED', hold])
            stock['inventory_reservation'].append([hold, shop, sku, qty, 'CONFIRMED'])
        stock['inventory_restock'].append([line, c, 1])
        for name in ('inbox', 'notice', 'outbox'):
            t[name].append([order, notice])
        t['payment_inbox'].extend([[order, returned], [order, paid]])
        t['refund_line'].append([refund, c, 87, 1, 7500, 'RESTOCKED', line])
        for table in (p['refunds'], channel['refunds'], t['refund']):
            table.append([order, attempt, refund, 2, 7500, 'JPY', 'REFUNDED'])
        t['refund'][-1].extend(['refund-' + key, 'RESOLVED'])
        p['orders'].append([order, attempt, 19500, 'JPY', 'PAID', 0, 7500])
        p['shop_limits'].extend([[order, 1, 12000, 0, 0], [order, 2, 7500, 0, 7500]])
        p['attempts'].append([order, attempt, 'PAID', 'pay-' + key])
        p['refund_lines'].append([refund, c, 87, 1, 7500])
        p['outbox'].extend([[order, attempt, 'PAID', 19500, None, None, True, paid],
                            [order, attempt, 'REFUNDED', 7500, refund, 2, True, returned]])
        channel['payment_attempt'].append([order, attempt, 19500, 'JPY', 'PAID'])
    return db


class SettlementTests(unittest.TestCase):
    def test_previous_round_and_unspent_stock(self):
        self.assertEqual(s.stock(3, 0), [[1, 87, 12, 0], [1, 88, 9, 0], [2, 87, 2, 0], [3, 87, 9, 0]])
        db = sample()
        db['inventory']['inventory'][:2] = [[1, 87, 10, 0], [1, 88, 5, 0]]
        self.assertEqual(s.audit(db, 3, 2), dict(orders=2, paid=39000, refunded=15000, pending=0,
                                               net=24000, notices=2, remaining_rounds=1, stock=s.stock(3, 2),
                                               confirmed_units=8, restocked_units=2))
        db['inventory']['inventory'][0][2] -= 1
        with self.assertRaisesRegex(RuntimeError, 'inventory.inventory'):
            s.audit(db, 3, 2)

    def test_swapped_identity_even_with_identical_totals(self):
        for service, name, column in [('inventory', 'inventory_restock', 1), ('channel', 'refunds', 1),
                                      ('trade', 'payment_inbox', 1), ('payment', 'refund_lines', 1),
                                      ('trade', 'notice', 1)]:
            db = sample()
            first, last = db[service][name][0], db[service][name][-1]
            first[column], last[column] = last[column], first[column]
            with self.assertRaisesRegex(RuntimeError, name):
                s.audit(db, 2, 2)

    def test_duplicate_and_unsettled(self):
        for service, name in [('inventory', 'inventory_restock'), ('channel', 'payment_attempt'),
                              ('trade', 'notice'), ('payment', 'refunds')]:
            db = sample()
            db[service][name].append(db[service][name][0])
            with self.assertRaisesRegex(RuntimeError, name):
                s.audit(db, 2, 2)
        db = sample()
        db['payment']['orders'][0][5] = 1
        with self.assertRaisesRegex(RuntimeError, 'payment.orders'):
            s.audit(db, 2, 2)

    def test_offsets_allow_extra_records_but_never_lag(self):
        report, ends = '', ''
        for group, (topic, count) in s.GROUPS.items():
            for part, point in enumerate([2 * count, 1, 0]):
                ends += f'{topic}:{part}:{point}\n'
                if point:
                    report += f'{group} {topic} {part} {point} {point} 0\n'
        self.assertEqual([r['extra'] for r in s.partitions(2, report, ends).values()], [1, 1])
        for rows, actual in [(report.replace('1 1 1 0', '1 0 1 1'), ends),
                             (report.splitlines()[0], ends), (report, ends.rsplit(':', 1)[0] + ':1')]:
            with self.assertRaises(RuntimeError):
                s.partitions(2, rows, actual)
        with self.assertRaises(RuntimeError):
            s.partitions(3, report, ends)

    def test_control_runs_only_external_operations_and_reads(self):
        db = sample(1)
        order, attempt, refund = db['trade']['refund'][0][:3]
        submit = f'purchase={order} status=AWAITING_PAYMENT'
        post = Mock(side_effect=[submit, submit, f'payment-result purchase={order} attempt={attempt} status=PENDING',
                                 f'refund-result refund={refund} status=PENDING'])
        command = Mock(side_effect=['channel-result status=' + x for x in ('PAID', 'PAID', 'REFUNDED')])

        def query(service, statement):
            self.assertTrue(all(stmt.startswith('SELECT') for stmt in statement.split(';\n')))
            if 'json_build_array' in statement:
                return '\n'.join(json.dumps([name, *row]) for name, rows in db[service].items() for row in rows)
            if 'shop_order' in statement:
                return '2'
            return 'RESTOCKED' if 'refund_line' in statement else '19500|7500|0'

        with patch.object(s, 'sql', side_effect=query), patch.object(s, 'offsets', return_value={}):
            result = s.Order(1, 1, post, command).run()
        self.assertEqual(result['totals']['net'], 12000)
        self.assertEqual(post.call_args_list[0], post.call_args_list[1])
        self.assertEqual([c.args[0] for c in post.call_args_list], ['/submit', '/submit', '/pay', '/refund'])
        self.assertEqual([c.args[1] for c in command.call_args_list], ['paid', 'notify', 'refunded'])
        self.assertEqual(len(result['times']['submit']), 2)
        self.assertIn('restocked_by_ms', result['times'])
