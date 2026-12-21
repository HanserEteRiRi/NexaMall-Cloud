from contextlib import ExitStack
import os
import sys
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import suite
sys.path.insert(0, str(suite.ROOT / 'scripts'))
import lab_report


class SuiteTests(unittest.TestCase):
    def test_install_failure_still_removes_owned_lab(self):
        with TemporaryDirectory() as tmp, ExitStack() as stack:
            from pathlib import Path
            home = Path(tmp) / 'fixture'
            stack.enter_context(patch.object(suite, 'HOME', home))
            stack.enter_context(patch.object(suite.lab, 'preflight'))
            stack.enter_context(patch.object(suite.lab, 'nodes', return_value={}))
            stack.enter_context(patch.object(suite.lab, 'headroom', return_value=10))
            stack.enter_context(patch.object(suite, 'images', return_value={}))
            stack.enter_context(patch.object(suite.scaling, 'save'))
            def fail(*args):
                home.mkdir()
                (home / 'nodes.json').touch()
                raise ValueError('stop')
            stack.enter_context(patch.object(suite, 'execute', side_effect=fail))
            delete = stack.enter_context(patch.object(suite.cluster, 'delete'))
            evidence = dict(images={}, runs={})
            with self.assertRaisesRegex(ValueError, 'stop'):
                suite.run_case('keda', evidence)
            delete.assert_called_once()
            self.assertFalse(evidence['runs']['keda']['passed'])

    def test_report_rejects_mixed_revisions(self):
        statuses = {name: dict(passed=True, removed=True) for name in suite.CASES}
        processes = {name: dict(passed=True) for name in ('workers', 'due', 'takeover', 'early')}
        meta = dict(revision='one', images={}, runs=statuses, processes=processes)
        with patch.object(lab_report, 'read', side_effect=[meta, dict(revision='two')]):
            with self.assertRaisesRegex(ValueError, 'Mixed revisions'):
                lab_report.summarize(None)

    def test_uncommitted_partition_blocks_report(self):
        partial = [dict(offsets=dict(end=[1, 2, 3], committed=[1, 1, 3]))]
        with self.assertRaisesRegex(ValueError, 'Uncommitted records'):
            lab_report.kafka(dict(timeline=partial, producer=dict(end=[1, 2, 3])))
