"""Offline E.5 interruption evidence and cleanup checks."""
import os
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import interruption as labcase


BASE = [['a', 1, 87, 1], ['b', 1, 88, 2], ['c', 2, 87, 1]]


class InterruptionTests(unittest.TestCase):
    def test_first_confirmation_differs_from_claim(self):
        trade = [[*r, 'CONFIRMING'] for r in BASE]
        stock = [[*r, 'RESERVED'] for r in BASE]
        labcase.check_intermediate(2, trade, stock, [], [])
        with self.assertRaises(RuntimeError):
            labcase.check_intermediate(1, trade, stock, [], [])
        stock[0][-1] = 'CONFIRMED'
        labcase.check_intermediate(1, trade, stock, [], [])
        with self.assertRaises(RuntimeError):
            labcase.check_intermediate(2, trade, stock, [], [])
        stock[1][-1] = 'CONFIRMED'
        with self.assertRaises(RuntimeError):
            labcase.check_intermediate(1, trade, stock, [], [])

    def test_restock_and_original_identity(self):
        lines = [[*r, 'CONFIRMED'] for r in BASE]
        refund = [['f', 'c', 1, 'PENDING']]
        stock = [['f', 'c', 1]]
        labcase.check_intermediate(7, lines, lines, refund, stock)
        for other in ([], stock * 2, [['f', 'a', 1]], [['g', 'c', 1]]):
            with self.assertRaises(RuntimeError):
                labcase.check_intermediate(7, lines, lines, refund, other)
        before = dict(lines=lines, restock=stock)
        saved = [['id', *r[1:], r[0]] for r in lines]
        order = dict(purchase='id', records=dict(trade=dict(line=saved), inventory=dict(inventory_restock=stock)))
        labcase.same_lines(before, order)
        saved[0][5] = 'other'
        with self.assertRaises(RuntimeError):
            labcase.same_lines(before, order)

    def test_stale_owner_and_wrong_clock(self):
        t = dict(owner='a', successor='b', exit_code=137, generation=2, new_generation=3,
                 victim_uid='v', successor_uid='s', original_claim_ms=5, intermediate_by_ms=10, kill_start_ms=15,
                 killed_by_ms=20, lag_zero_ms=25, expires_ms=30, claimed_ms=32, finished_ms=38,
                 remaining_at_observation_ms=10, expired_to_claim_ms=2, claim_to_finish_ms=6,
                 observed_kill_to_finish_ms=18)
        labcase.validate(t)
        for key, value in dict(exit_code=0, successor='a', new_generation=4, successor_uid='v', lag_zero_ms=30,
                               claimed_ms=29, expired_to_claim_ms=1, observed_kill_to_finish_ms=19).items():
            with self.subTest(key=key), self.assertRaises(RuntimeError):
                labcase.validate({**t, key: value})

    def test_stale_log_cannot_arm_kill(self):
        claim = 'recovery-claim owner=pod-id lease=Lease[id=id, generation=3] claimed_ms=10'
        marker = 'local-checkpoint=confirmed'
        with patch.object(labcase, 'sql', return_value='pod-id|3|100'), patch.object(labcase, 'logs') as logs:
            order = SimpleNamespace(purchase='id')
            logs.return_value = marker + '\n' + claim
            self.assertIsNone(labcase.paused(order, ['pod'], 'confirmed'))
            logs.return_value = claim + '\n' + marker
            self.assertEqual(3, labcase.paused(order, ['pod'], 'confirmed')['generation'])

    def test_swapped_container_never_receives_signal(self):
        def pod(digit):
            status = dict(ready=True, containerID='containerd://' + digit * 64)
            return dict(spec=dict(nodeName='node'), metadata=dict(uid='uid'), status=dict(containerStatuses=[status]))
        with patch.object(labcase, 'owned', return_value=['node']), patch.object(labcase, 'get', return_value=pod('a')), \
                patch.object(labcase.lab, 'run') as command:
            with self.assertRaisesRegex(RuntimeError, 'Stale'):
                labcase.kill({'pod': pod('b')}, dict(victim='pod'))
            command.assert_not_called()

    def test_marker_cleanup_on_failed_injection(self):
        pod = dict(spec=dict(containers=[dict(args=['--trade.pause=armed-delivery'])]))
        order = Mock()
        order.notify.side_effect = RuntimeError('channel failure')
        with patch.object(labcase, 'owned'), patch.object(labcase, 'workers', return_value={'a': pod, 'b': pod}), \
                patch.object(labcase, 'sql', return_value='t'), patch.object(labcase, 'k') as k:
            with self.assertRaisesRegex(RuntimeError, 'channel failure'):
                labcase.run(1, order)
            calls = [call.args for call in k.call_args_list]
            self.assertEqual([('a', 'touch'), ('b', 'touch'), ('b', 'rm'), ('a', 'rm')],
                             [(args[3], args[5]) for args in calls])
            self.assertTrue(all(args[-1] == '/tmp/nm-pause-confirmed' for args in calls))
