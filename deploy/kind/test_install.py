"""No cluster, shell, or image pulls are required for these checks."""
from contextlib import ExitStack, redirect_stdout
import io
import os
from types import SimpleNamespace
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import accept
import identity
import lab


class InstallationTests(unittest.TestCase):
    def run_steps(self, fail=False):
        events = []

        def record(*objects, **kwargs):
            for obj in objects:
                meta = obj['metadata']
                events.append((obj['kind'], meta['name']))
                if fail and obj['kind'] == 'NetworkPolicy':
                    raise RuntimeError('policy rejected')

        with ExitStack() as ctx:
            ctx.enter_context(redirect_stdout(io.StringIO()))
            for target in ('accept.preflight', 'accept.owned', 'identity.k'):
                ctx.enter_context(patch(target))
            ctx.enter_context(patch.object(identity, 'apply', side_effect=record))
            for target in ('cluster.create', 'cluster.check', 'identity.permissions',
                           'accept.load_images', 'identity.rotation', 'database.postgres',
                           'database.initialize', 'broker.broker', 'broker.topics', 'migrate.load',
                           'migrate.check', 'releases.install', 'releases.lifecycle',
                           'network.verify', 'releases.audit'):
                ctx.enter_context(patch(target, new=lambda *args, t=target: events.append(t)))
            if fail:
                with self.assertRaisesRegex(RuntimeError, 'policy rejected'):
                    accept.acceptance(True)
            else:
                accept.acceptance(True)
        return events

    def test_cold_install_and_upgrade_under_isolation(self):
        events = self.run_steps()
        self.assertEqual(events[2:6], [('Namespace', 'mall'), ('Namespace', 'infra'),
                                      ('NetworkPolicy', 'default-deny'), ('NetworkPolicy', 'default-deny')])
        last = max(i for i, obj in enumerate(events) if isinstance(obj, tuple) and obj[0] == 'NetworkPolicy')
        for step in ('identity.rotation', 'database.postgres', 'database.initialize',
                     'broker.broker', 'broker.topics', 'migrate.check', 'releases.install',
                     'releases.lifecycle', 'network.verify'):
            self.assertGreater(events.index(step), last)
        self.assertLess(events.index('releases.install'), events.index('releases.lifecycle'))

    def test_policy_failure_prevents_workloads(self):
        self.assertEqual(self.run_steps(True)[-1], ('NetworkPolicy', 'default-deny'))

    def test_cold_limits_stop_before_docker(self):
        for memory, volumes in [(7, []), (12, [4]), (12, [40, 4]), (12, [40, 40, 10])]:
            with self.subTest(memory=memory, volumes=volumes), patch('lab.headroom', return_value=memory), \
                    patch('lab.docker_disk', return_value='data'), patch('lab.run') as run, \
                    patch('lab.shutil.disk_usage', side_effect=[SimpleNamespace(free=v << 30) for v in volumes]):
                with self.assertRaises(RuntimeError):
                    accept.cluster.create()
                run.assert_not_called()

    def test_transfer_stops_below_five(self):
        with patch('lab.preflight'), patch('lab.headroom', side_effect=[10, 4]), \
                patch('lab.subprocess.Popen') as process, redirect_stdout(io.StringIO()):
            process.return_value.__enter__.return_value.poll.return_value = None
            with self.assertRaisesRegex(RuntimeError, 'memory pressure'):
                lab.guarded(['docker', 'save'])
            process.return_value.__enter__.return_value.terminate.assert_called_once()
