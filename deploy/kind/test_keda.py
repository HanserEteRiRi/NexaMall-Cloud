import os
import unittest

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import keda


class ResultsTests(unittest.TestCase):
    def test_consumer_is_restricted_to_db_broker_dns_and_scrape(self):
        policies = {p['metadata']['name']: p['spec'] for p in keda.policies()}
        ports = {p['port'] for route in policies['consumer']['egress'] for p in route['ports']}
        self.assertEqual(ports, {53, 5432, 9092})
        self.assertNotIn('keda-operator', str(policies['results-to-postgres']))
        self.assertIn('keda-operator', str(policies['results-to-kafka']))

    def test_ending_lag_is_insufficient_without_a_partition_commit(self):
        from unittest.mock import patch
        with patch('keda.replay_events.offsets', return_value=dict(
                end=[10, 10, 12], committed=[10, 10, 11], lag=[0, 0, 0])):
            with self.assertRaises(RuntimeError):
                keda.verified_offsets([10, 10, 12])

    def test_assignment_callback_does_not_prove_work(self):
        before = {'old': {'counters': {'duplicate': 100}}}
        peaks = {'old': {'duplicate': 200}, 'new': {'assigned': 1}}
        with self.assertRaises(RuntimeError):
            keda.duplicate_delta(peaks, before, True)
        peaks['new']['duplicate'] = 40
        self.assertEqual(keda.duplicate_delta(peaks, before, True), {'old': 100, 'new': 40})
