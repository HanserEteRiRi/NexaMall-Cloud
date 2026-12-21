import os
import unittest

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
from fault import check_alerts, check_clock, correlate


class FaultTests(unittest.TestCase):
    def test_lag_must_reach_zero_before_takeover(self):
        t = dict(paid_outbox_ms=1, refund_outbox_ms=2, stock_visible_by_ms=3, kill_start_ms=4, killed_by_ms=5,
                 lag_zero_ms=6, expires_ms=15, claimed_ms=16, finished_ms=18, observed_kill_to_finish_ms=13,
                 remaining_at_observation_ms=10, expired_to_claim_ms=1, claim_to_finish_ms=2)
        check_clock(t)
        for change in [dict(lag_zero_ms=15), dict(claimed_ms=14), dict(observed_kill_to_finish_ms=3)]:
            with self.assertRaises(RuntimeError):
                check_clock({**t, **change})

    def test_reject_duplicate_notification_or_changed_fingerprint(self):
        firing = dict(name='RestockStalled', status='firing', fingerprint='incident', received_ms=1)
        resolved = dict(firing, status='resolved', received_ms=2)
        check_alerts([firing, resolved])
        for alerts in [[firing], [firing, firing, resolved], [firing, dict(resolved, fingerprint='new')]]:
            with self.assertRaises(RuntimeError):
                check_alerts(alerts)

    def test_correlate_instance_and_line_not_just_order(self):
        report = dict(timeline=dict(victim='one', successor_pod='two', generation=2, new_generation=3,
                                    stock_line='id|reservation|1'),
                      events=[dict(event='restock.request', nm_instance='one', generation='2', refund_line_id='id'),
                              dict(event='restock.finished', nm_instance='two', generation='3', refund_line_id='id')])
        correlate(report)
        report['events'][1]['refund_line_id'] = 'unrelated'
        with self.assertRaises(RuntimeError):
            correlate(report)
