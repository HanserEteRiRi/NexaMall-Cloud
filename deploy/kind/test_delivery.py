import os
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import delivery


class CleanupTest(unittest.TestCase):
    def test_never_cleanup_existing_lab(self):
        with patch('lab.preflight'), patch('lab.nodes', return_value={'other': 'id'}), patch(
                'cluster.delete') as delete, self.assertRaisesRegex(RuntimeError, 'already exists'):
            with delivery.isolated({}):
                self.fail()
        delete.assert_not_called()

    def test_exception_in_owned_experiment(self):
        row = {}
        with TemporaryDirectory() as tmp:
            home = Path(tmp) / 'owned'

            def create():
                home.mkdir()
                (home / 'nodes.json').touch()

            def delete():
                (home / 'nodes.json').unlink()
                home.rmdir()

            with patch('delivery.HOME', home), patch('lab.preflight'), patch('lab.nodes', return_value={}), \
                 patch('delivery.capacity'), patch('cluster.create', create), patch('cluster.check'), \
                 patch('lab.owned'), patch('lab.k', return_value=''), patch('releases.helm', return_value=''), \
                 patch('cluster.delete', delete), self.assertRaisesRegex(RuntimeError, 'exercise failed'):
                with delivery.isolated(row):
                    raise RuntimeError('exercise failed')
            self.assertTrue(row['removed'])
