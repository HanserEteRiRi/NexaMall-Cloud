import os
import unittest
from unittest.mock import Mock, patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import expand


class ExpandTest(unittest.TestCase):
    def test_no_rewriting_old_history(self):
        rows = [f'{i}|{i}|123|t' for i in range(1, 8)]
        expand.verify_history(rows[:-1], rows)
        for new in (rows[:-1], ['1|1|0|t'] + rows[1:], rows[:-1] + ['7|7|123|f']):
            with self.assertRaises(RuntimeError):
                expand.verify_history(rows[:-1], new)

    def test_denied_promotion(self):
        bundle = Mock()
        with patch('migrate.migrate') as job:
            with self.assertRaisesRegex(RuntimeError, 'V999'):
                expand.promote(bundle, broken=True)
            job.side_effect = RuntimeError('Failure')
            with self.assertRaisesRegex(RuntimeError, 'Failure'):
                expand.promote(bundle)
        bundle.deploy.assert_not_called()

    def test_no_downgrade_and_backfill_twice(self):
        with patch('expand.history', return_value='expanded'), patch('expand.sql', side_effect=['2', '0', '3']):
            with self.assertRaisesRegex(RuntimeError, 'rolled back'):
                expand.after_rollback(['original'], 3)
            self.assertEqual(expand.after_rollback(['expanded'], 3), [2, 0])
