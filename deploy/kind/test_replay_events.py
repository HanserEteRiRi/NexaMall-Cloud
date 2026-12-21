"""Offline checks for the bounded two-round replay. No broker or cluster access."""
import os
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import replay_events as replay

PAID = '1' * 64
REFUND = '2' * 64
INBOX = f'b|order|{REFUND}\na|order|{PAID}'
OUTBOX = 'a|order|PAID\nb|order|REFUNDED'


def row(partition, point, end):
    return f'{replay.GROUP} {replay.TOPIC} {partition} {point} {end} - - - -'


class ReplayTests(unittest.TestCase):
    def test_reads_partition_order_without_resetting_group(self):
        report = '\n'.join(['GROUP TOPIC PARTITION ...', row(2, 38, 42), row(0, '-', 20), row(1, 3, 3)])
        with patch.object(replay, 'owned'), patch.object(replay, 'consumer', return_value=report) as cli:
            self.assertEqual(replay.offsets(), dict(end=[20, 3, 42], committed=[0, 3, 38],
                                                   lag=[20, 0, 4], total_lag=24))
            cli.assert_called_once_with('--describe', '--group', replay.GROUP)

    def test_only_empty_unassigned_partitions_may_be_absent(self):
        def ends(n):
            return '\n'.join(f'{replay.TOPIC}:{i}:{value}' for i, value in enumerate([0, n, 2]))
        self.assertEqual(replay._points(row(2, 2, 2), ends(0))['end'], [0, 0, 2])
        for report, actual in [(row(2, 2, 2), ends(3)), (row(2, 3, 2), ends(0)),
                               (row(2, 2, 2) + '\n' + row(2, 2, 2), ends(0)),
                               (row(3, 0, 0), ends(0))]:
            with self.assertRaises(RuntimeError):
                replay._points(report, actual)

    def test_order_and_pair_of_original_digests(self):
        with patch.object(replay, 'sql', side_effect=[INBOX, OUTBOX]):
            self.assertEqual(replay._seeds(), [PAID, REFUND])
        for inbox, outbox in [(INBOX, OUTBOX.replace('PAID', 'FAILED')),
                              (INBOX, OUTBOX.replace('a|', 'other|')),
                              (INBOX, OUTBOX + '\nc|order|PAID'),
                              (INBOX.replace(PAID, REFUND), OUTBOX),
                              (INBOX.replace('b|order', 'b|second'), OUTBOX.replace('b|order', 'b|second'))]:
            with patch.object(replay, 'sql', side_effect=[inbox, outbox]), self.assertRaises(RuntimeError):
                replay._seeds()

    def test_wrong_round_or_extra_data_prevents_publishing(self):
        with patch.object(replay, 'preflight'), patch.object(replay, 'offsets') as offsets, \
                patch.object(replay, '_produce') as produce, patch.object(replay, '_seeds') as seeds:
            for number, end, lag in [(0, [0, 0, 2], 0), (3, [0, 0, 2], 0), (1, [0, 0, 2], 1),
                                     (1, [1, 1, 0], 0), (1, [0, 0, 3], 0), (2, [0, 0, 2], 0),
                                     (2, [12000, 12002, 11999], 0)]:
                offsets.return_value = dict(end=end, total_lag=lag)
                with self.assertRaises(RuntimeError):
                    replay.publish(number)
            produce.assert_not_called()
            seeds.assert_not_called()

    def test_two_rounds_and_incomplete_ack(self):
        with patch.object(replay, 'preflight'), patch.object(replay, 'offsets') as offsets, \
                patch.object(replay, '_produce') as produce, patch.object(replay, '_seeds', return_value=[PAID, REFUND]):
            before = [0, 2, 0]
            for number in (1, 2):
                offsets.return_value = dict(end=before, total_lag=0)
                after = [n + 12000 for n in before]
                report = dict(round=number, end=after, before=before, per_partition=[12000] * 3,
                              sent=36000, started_ms=1000, finished_ms=1100, elapsed_ms=100)
                produce.return_value = report
                self.assertEqual(replay.publish(number), report)
                produce.assert_called_with(number, [PAID, REFUND])
                produce.return_value = dict(report, sent=35999)
                with self.assertRaises(RuntimeError):
                    replay.publish(number)
                before = after

    def test_replay_pod_has_no_token_or_persistent_volume(self):
        pod = replay._pod('sample', 1, [PAID, REFUND])
        self.assertEqual(pod['metadata']['labels'], {'app': 'topics'})
        spec = pod['spec']
        self.assertEqual(spec['restartPolicy'], 'Never')
        self.assertEqual(spec['serviceAccountName'], 'topics')
        self.assertFalse(spec['automountServiceAccountToken'])
        self.assertTrue(all('emptyDir' in v or 'configMap' in v for v in spec['volumes']))
        container, = spec['containers']
        self.assertEqual(container['command'][-4:], ['Replay', '1', PAID, REFUND])
        self.assertEqual(container['securityContext']['capabilities']['drop'], ['ALL'])
        self.assertTrue(container['securityContext']['readOnlyRootFilesystem'])
