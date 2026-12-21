import os
import unittest

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
from rollout import assert_rollback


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
