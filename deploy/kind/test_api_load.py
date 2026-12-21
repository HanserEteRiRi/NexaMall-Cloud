"""D.5 offline tests. No network, cluster or wall-clock workload."""
from concurrent.futures import Future
from contextlib import redirect_stdout
from io import StringIO
import json
import unittest
from unittest.mock import patch

import api_load as load

POD = 'trade-api-9585b94b7-2ncdb'
BODY = b'purchase=019b1234-0001-7000-8000-000000000002 status=PAID'


class LoadTests(unittest.TestCase):
    def test_fresh_connections_validate_body_and_pod(self):
        with patch.object(load, 'HTTPConnection') as factory:
            conn = factory.return_value
            response = conn.getresponse.return_value.__enter__.return_value
            response.status = 200
            response.read.return_value = BODY
            response.getheader.return_value = POD
            self.assertEqual(load.query(), ('ok', POD))
            conn.request.assert_called_once_with('POST', '/query', b'buyer=7&key=resident',
                                                 {'Content-Type': 'application/x-www-form-urlencoded',
                                                  'Connection': 'close'})
            response.read.return_value = BODY.replace(b'PAID', b'CLOSED')
            self.assertEqual(load.query(), ('invalid_response', None))
            response.read.return_value = BODY
            response.getheader.return_value = 'untrusted label'
            self.assertEqual(load.query(), ('invalid_pod', None))
            response.status = 503
            self.assertEqual(load.query(), ('http_503', None))
            conn.request.side_effect = TimeoutError('secret')
            self.assertEqual(load.query(), ('timeout', None))
            self.assertEqual(factory.call_count, 5)
            self.assertEqual(conn.close.call_count, 5)

    def test_successes_only_and_no_raw_data(self):
        stats = load.Stats('step', 1000, 5, 150)
        stats.add(('timeout', None, 1020, 2000000000))
        self.assertIsNone(stats.report()['p95_ms'])
        for n in range(100, 0, -1):
            stats.add(('ok', POD, 1000 + n, n * 1000000))
        report = stats.report()
        self.assertEqual((report['p95_ms'], report['p99_ms']), (95, 99))
        self.assertEqual(report['first_ms'], {POD: 1001})
        self.assertEqual((report['throughput'], report['errors'], report['dropped']), (20, 1, 649))

    def test_full_schedule_under_saturation(self):
        class Pool:
            def __init__(self, max_workers):
                self.limit = max_workers
                self.running = []
                self.now = 0
                self.peak = 0

            def __enter__(self):
                return self

            def __exit__(self, *args):
                pass

            def submit(self, fn):
                future = Future()
                self.running.append((self.now, future))
                self.peak = max(self.peak, len(self.running))
                return future

            def sleep(self, seconds):
                self.now += round(seconds * load.SECOND)
                while self.running and self.running[0][0] + 100000000 <= self.now:
                    start, future = self.running.pop(0)
                    future.set_result(('ok', POD, start // 1000000 + 100, 100000000))

        pool = Pool(8)
        with patch.object(load, 'ThreadPoolExecutor', return_value=pool) as executor, \
                patch.object(load.time, 'monotonic_ns', side_effect=lambda: pool.now), \
                patch.object(load.time, 'time_ns', return_value=0), \
                patch.object(load.time, 'sleep', side_effect=pool.sleep), redirect_stdout(StringIO()) as out:
            load.run()
        executor.assert_called_once_with(max_workers=8)
        self.assertEqual(pool.peak, 8)
        records = [json.loads(line) for line in out.getvalue().splitlines()]
        self.assertEqual(len(records), 55)
        summary = records.pop()
        self.assertEqual(summary['kind'], 'summary')
        self.assertEqual(summary['first_ms'], {POD: 100})
        self.assertEqual([row['start_ms'] for row in records], list(range(0, 270000, 5000)))
        self.assertEqual(summary['end_ms'], 270000)
        for name, total in [('warmup', 125), ('step', 6750), ('steady', 11250), ('cooldown', 375)]:
            result = summary['phases'][name]
            self.assertEqual(result['planned'], total)
            self.assertEqual(result['dropped'] > 0, name in ('step', 'steady'))
            for key in ('sent', 'ok', 'dropped', 'errors'):
                self.assertEqual(result[key], sum(w[key] for w in records if w['phase'] == name))
        for row in records:
            self.assertEqual(row['kind'], 'window')
            self.assertEqual(row['planned'], row['sent'] + row['dropped'])
            self.assertEqual(row['sent'], row['ok'] + row['errors'])
            self.assertEqual(row['ok'], sum(row['pods'].values()))
