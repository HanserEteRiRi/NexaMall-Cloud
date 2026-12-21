"""Offline E.5.3 proof and cleanup checks. No cluster or background processes."""
import os
import unittest
from unittest.mock import Mock, call, patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import outage


def proof():
    return dict(initial=dict(event_id='event', generation=0, sent=False),
                retry=dict(event_id='event', generation=2, sent=False),
                paused=dict(event_id='event', generation=2, sent=False, observed_ms=100, lease_until_ms=150),
                sent=dict(event_id='event', generation=3, sent=True, sent_ms=151),
                ack=[2, 4], redelivery=[2, 5], receipts=[['APPLIED', 2, 4], ['DUPLICATE', 2, 5]])


class OutageTests(unittest.TestCase):
    def test_correlates_purchase_and_offsets(self):
        evidence = proof()
        text = """
            payment-ack event_id=event partition=2 offset=4
            payment-inbox=DUPLICATE purchase=another partition=2 offset=5
            payment-inbox=APPLIED purchase=order partition=2 offset=4
            payment-inbox=DUPLICATE purchase=order partition=2 offset=5
            payment-ack event_id=another partition=2 offset=5
            """
        self.assertEqual(outage.acknowledged(text, 'event'), evidence['ack'])
        self.assertEqual(outage.receipts(text, 'order'), evidence['receipts'])
        outage.check(evidence)

    def test_rejects_wrong_identity_early_retry_and_unrelated_duplicates(self):
        for field, changes in [('retry', dict(event_id='another')), ('paused', dict(sent=True)),
                               ('sent', dict(generation=2)), ('sent', dict(sent_ms=149))]:
            evidence = proof()
            evidence[field].update(changes)
            with self.assertRaisesRegex(RuntimeError, 'lease'):
                outage.check(evidence)
        for field, value in [('ack', [1, 4]), ('redelivery', [2, 4]),
                             ('receipts', [['APPLIED', 2, 4], ['DUPLICATE', 2, 6]])]:
            evidence = proof()
            evidence[field] = value
            with self.assertRaisesRegex(RuntimeError, 'Duplicate'):
                outage.check(evidence)

    def test_restore_after_notification_failure(self):
        order = Mock()
        order.notify.side_effect = RuntimeError('notice failed')
        pause = Mock()
        with patch.object(outage, 'owned'), patch.object(outage, 'workers', return_value=['publisher']), \
                patch.object(outage, 'topology'), patch.object(outage, 'k') as k, \
                patch.object(outage, 'stopped', return_value=True), patch.object(outage, 'sql', return_value='1'):
            with self.assertRaisesRegex(RuntimeError, 'notice failed'):
                outage.run(order, pause)
        self.assertEqual(pause.call_args_list, [call('ack'), call('')])
        self.assertEqual(k.call_args_list[-2:], [
            call('-n', 'infra', 'scale', 'sts/kafka', '--replicas=1'),
            call('-n', 'infra', 'rollout', 'status', 'sts/kafka', '--timeout=210s')])
        order.refund.assert_not_called()

    def test_no_scale_down_when_volume_retention_is_unsafe(self):
        sts = dict(status=dict(readyReplicas=1),
                   spec=dict(replicas=1, persistentVolumeClaimRetentionPolicy=dict(whenScaled='Delete')))
        with patch.object(outage, 'get', return_value=sts), patch.object(outage, 'k') as k:
            with self.assertRaisesRegex(RuntimeError, 'persistent'):
                outage.disconnect(Mock(), dict(timeline={}))
        k.assert_not_called()
