import os
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import hpa
import scaling


class ScalingTests(unittest.TestCase):
    def test_capacity_must_be_ready_and_return_to_one(self):
        fixed = dict(ready=1, requested=1, db={'connections': 3})
        target = dict(fixed, ready=2, requested=2, controller={'desired': 2})
        scaling.check([fixed], False, 4)
        scaling.check([target, fixed], True, 12)
        for samples, mode in [([target], True), ([target], False), ([fixed], True),
                              ([dict(target, ready=1), fixed], True), ([dict(fixed, db={'connections': 5})], False)]:
            with self.assertRaises(RuntimeError):
                scaling.check(samples, mode, 4)

    def test_pod_transition_and_receipt_have_separate_clocks(self):
        point = dict(pods={'api': dict(created_ms=15, ready_ms=1015)})
        report = dict(timeline=[point], summary=dict(first_ms={'api': 1400}))
        data = hpa.receipt(report)['api']
        self.assertEqual((1000, 385), (data['cold_ms'], data['ready_to_first_ms']))

    @patch('hpa.apply')
    def test_load_is_time_limited_and_tokenless(self, apply):
        hpa.launch('api-load-fixed')
        spec = apply.call_args.args[0]['spec']
        self.assertFalse(spec['automountServiceAccountToken'])
        self.assertLessEqual(spec['activeDeadlineSeconds'], 310)
        self.assertEqual(spec['restartPolicy'], 'Never')
