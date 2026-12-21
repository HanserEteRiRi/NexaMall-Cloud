import os
import unittest

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
from unittest.mock import patch
from rollout import assert_rollback, wait_restored


class RolloutTest(unittest.TestCase):
    def test_reject_partial_failed_or_wrong_digest_rollback(self):
        before = dict(payment=1, trade=2)
        after = dict(payment=3, trade=2)
        statuses = ['superseded', 'failed', 'deployed']
        assert_rollback(before, after, statuses, 'old', 'old')
        for versions, history, ref in ((dict(after, trade=3), statuses, 'old'),
                                       (after, ['failed', 'failed'], 'old'),
                                       (dict(after, payment=2), statuses, 'old'),
                                       (after, statuses, 'new')):
            with self.assertRaisesRegex(RuntimeError, 'rollback failed'):
                assert_rollback(before, versions, history, 'old', ref)

    def test_worker_is_a_separate_rollback_barrier(self):
        spec = dict(replicas=1, template=dict(spec=dict(containers=[dict(image='old')])))
        status = dict(availableReplicas=1, updatedReplicas=1, observedGeneration=3)
        ready = dict(spec=spec, status=status, metadata=dict(generation=3))
        pending = dict(ready, status=dict(status, availableReplicas=0))
        result = {}
        with patch('rollout.k') as wait, patch('rollout.get', side_effect=[ready, pending, ready, ready]):
            with self.assertRaisesRegex(RuntimeError, 'payment-worker'):
                wait_restored('old', result)
            self.assertNotIn('payment-worker_restored_ms', result)
            wait_restored('old', result)
            self.assertIn('payment-worker_restored_ms', result)
            self.assertEqual(wait.call_count, 4)
