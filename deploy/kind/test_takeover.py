"""Check that observing a takeover never drives business state."""
from contextlib import redirect_stdout
from io import StringIO
import os
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import takeover


class TakeoverTests(unittest.TestCase):
    def observe(self, survivors, start=101):
        def query(service, statement):
            self.assertEqual(service, 'trade')
            self.assertTrue(statement.strip().startswith('SELECT'))
            if 'state FROM' in statement:
                return 'RESTOCKED'
            if 'IS NULL' in statement:
                return 't'
            return '3|107'

        def logs(name):
            if name not in survivors:
                return ''
            claim = f'owner={name}-process lease=Lease[id=x, generation=3]'
            return (f'recovery-claim {claim} claimed_ms={start}\n'
                    f'recovery-finish {claim} done=true applied=1')

        with patch.object(takeover, 'sql', side_effect=query), patch.object(takeover, 'logs', side_effect=logs), \
                patch.object(takeover, 'workers', return_value={'other': {}, 'new': {}}), \
                patch.object(takeover, 'verify') as verify, redirect_stdout(StringIO()) as out:
            takeover.observe('x', ('old-process', 2, 100, 80, 'old'), {'old': {}, 'other': {}})
            verify.assert_called_once_with()
            return out.getvalue()

    def test_one_successor_reaches_full_audit(self):
        self.assertIn('total_ms 27', self.observe({'other'}))
        self.assertIn('successor new', self.observe({'new'}))

    def test_missing_duplicate_and_early_claims_fail(self):
        for names in (set(), {'other', 'new'}):
            with self.assertRaisesRegex(RuntimeError, 'exactly one'):
                self.observe(names)
        with self.assertRaisesRegex(RuntimeError, 'premature'):
            self.observe({'other'}, start=99)
