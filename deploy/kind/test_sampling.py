"""Offline sampling: no live Pods, database or clocks needed for rank and slot checks."""
import json
import os
from threading import Event
import unittest
from unittest.mock import Mock, patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import sampling as s

TRACE = '12345678-abcd-1234-abcd-123456789abc'


class SamplingTests(unittest.TestCase):
    def test_pool_nearest_rank_and_count_failures_and_missed_slots(self):
        rows = [dict(result='ok', elapsed_ns=i*1_000_000 + 6) for i in range(101, 0, -1)]
        rows.extend([dict(result='rpc_error', elapsed_ns=10**11), dict(result='dropped')])
        self.assertEqual(s.summarize(rows), dict(planned=103, sent=102, ok=101, errors=1, dropped=1,
                                               p95_ms=96.000006, p99_ms=100.000006, below_100_successes=False))
        self.assertIsNone(s.summarize(rows[-2:])['p95_ms'])

    def test_probe_only_uses_control_and_counts_partial_failure(self):
        post = Mock(side_effect=[f'trace={TRACE} errors=2', 'unexpected.secret', f'trace={TRACE} errors=0'])
        self.assertEqual(s.probe(post)['result'], 'rpc_error')
        self.assertEqual(s.probe(post), dict(result='bad_reply'))
        self.assertEqual(s.probe(post)['result'], 'ok')
        self.assertTrue(all(c.args == ('/probe', {'target': 'cluster'}) for c in post.call_args_list))

    def test_read_only_queues_partial_outage_is_not_zero(self):
        report = 'confirmation|2|100|1010\nrestock|1|800|1010\n|3|800|1010'
        with patch.object(s, 'k', side_effect=[report, RuntimeError('secret')]) as k:
            row = s.backlog()
        for call in k.call_args_list:
            self.assertNotRegex(call.kwargs['data'].lower(), r'\b(insert|delete|update|alter|truncate)\b')
            self.assertEqual(call.kwargs['timeout'], 5)
        self.assertNotIn('secret', json.dumps(row))
        self.assertEqual(row['trade']['by_kind']['confirmation']['count'], 2)
        peaks = s.peaks([row, dict(result='dropped')])
        self.assertEqual(peaks['trade'], dict(observed=1, missed=1, count=3, oldest_ms=800))
        self.assertIsNone(peaks['payment']['count'])

    def test_overrun_skips_expired_slots_no_catchup(self):
        stop = Event()
        rows = []

        def measure():
            if len(rows) == 3:
                stop.set()
            return dict(result='ok')

        with patch.object(s.time, 'monotonic_ns', side_effect=[0, 0, 35, 35, 35, 35, 35, 35, 35, 38]):
            s.collect(rows, measure, 0, 10, stop)
        s.finish(rows, 5, 100, 2500)
        self.assertEqual([r['result'] for r in rows], ['ok', 'dropped', 'dropped', 'ok', 'dropped'])
        self.assertEqual(rows[3]['due_ms'], 7600)
        self.assertEqual(rows[3]['late_ns'], 5)

    def test_exception_keeps_recomputable_samples_and_drains_both_threads(self):
        output = {}
        requested, polled = Event(), Event()

        def post(*args):
            requested.set()
            if not polled.wait(3):
                raise AssertionError('Queue polling blocked')
            raise RuntimeError('secret')

        def poll():
            polled.set()
            return dict(trade=dict(count=1, oldest_ms=2), payment=dict(count=0, oldest_ms=0))

        with patch.object(s, 'backlog', side_effect=poll), self.assertRaisesRegex(RuntimeError, 'body'):
            with s.window(output, post):
                self.assertTrue(requested.wait(3) and polled.wait(3))
                raise RuntimeError('body')
        self.assertTrue(output['aborted'])
        self.assertEqual(output['summary'], s.summarize(output['samples']))
        self.assertGreaterEqual(output['summary']['errors'], 1)
        self.assertNotIn('secret', json.dumps(output))
        self.assertEqual(output['queue_peaks']['trade']['oldest_ms'], 2)
        self.assertGreaterEqual(output['drained_ms'], output['end_ms'])
