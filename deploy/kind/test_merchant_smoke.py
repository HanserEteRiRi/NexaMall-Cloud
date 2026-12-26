"""Offline checks for the isolated merchant image probe."""
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
import merchant_smoke as gate
import merchant_image
sys.path.pop(0)


class MerchantBaselineTests(unittest.TestCase):
    def test_compare_high_by_component_and_version_independent_of_report_source(self):
        rows = merchant_image.read(merchant_image.ROOT / 'docs/evidence/m7-d/summary.json')['gate']['high']
        self.assertEqual(merchant_image.compare_to_d([dict(row, sources=['merchant']) for row in rows]),
                         dict(inherited=13, added=[], removed=[]))
        delta = merchant_image.compare_to_d(rows[1:] + [dict(rows[0], installed='synthetic')])
        self.assertEqual(delta['inherited'], 12)
        self.assertEqual(len(delta['removed']), 1)
        self.assertEqual(len(delta['added']), 1)
        self.assertEqual(delta['added'][0][2], 'synthetic')


class MerchantSmokeTests(unittest.TestCase):
    def setUp(self):
        self.runtime = dict(Image='image', Mounts=[], State=dict(Pid=42, Running=True),
                            Config=dict(User='10001:10001'), HostConfig=dict(NetworkMode='container:db'))
        self.processes = '42 10001 java'
        self.calls = []
        self.roles = {}
        self.status = '0'
        self.versions = '1\n2\n3\n4\n5\n6\n7\n8\n9\n10\n11'
        self.logs = 'merchant-ready categories=3'
        self.keys = self.enterContext(patch.object(gate, 'credentials', return_value=('public', b'archive')))
        self.db = self.enterContext(patch.object(gate, 'container', return_value='db'))
        self.wait = self.enterContext(patch.object(gate, 'wait_for'))
        self.enterContext(patch.object(gate, 'docker', side_effect=self.invoke))

    def invoke(self, op, *args, **options):
        self.calls.append((op, *args))
        if op == 'create':
            self.assertEqual(args[:3], ('--pull=never', '--network', 'container:db'))
            self.assertEqual(args[-1], 'image')
            env = options['env']
            mode = env['MERCHANT_MODE']
            self.roles[mode] = env
            return mode
        if op == 'exec' and '-c' in args:
            return self.versions
        if op == 'wait':
            return self.status
        if op == 'cp':
            self.assertEqual(options, dict(input=b'archive'))
        if op == 'logs':
            return self.logs
        if op == 'inspect':
            return 'false' if '-f' in args else json.dumps([self.runtime])
        if op == 'top':
            return self.processes

    def removed(self):
        return [call[-1] for call in self.calls if call[0] == 'rm']

    def test_separate_roles_same_image_loopback_and_redacted_report(self):
        result = gate.smoke('image')
        self.assertEqual(result, dict(uid=10001, pid1='java', mounts=[], migrations=11,
                                      network='shared-loopback', port=18083, categories=3))
        self.keys.assert_called_once_with('merchant')
        self.assertEqual(self.db.call_args.args[0], 'none')
        self.assertEqual(self.db.call_args.args[-2:], ('--tmpfs', '/var/lib/postgresql/data'))
        migrate, serve = self.roles['migrate'], self.roles['serve']
        self.assertEqual(migrate['SPRING_DATASOURCE_USERNAME'], 'merchant_migrate')
        self.assertEqual(serve['SPRING_DATASOURCE_USERNAME'], 'merchant_app')
        self.assertNotEqual(migrate['SPRING_DATASOURCE_PASSWORD'], serve['SPRING_DATASOURCE_PASSWORD'])
        for env in (migrate, serve):
            self.assertNotIn(env['SPRING_DATASOURCE_PASSWORD'], str(self.calls))
        self.assertEqual(serve['NM_TLS_DIR'], '/merchant-tls')
        self.assertEqual(serve['MERCHANT_PORT'], str(result['port']))
        self.assertIn('/dev/tcp/127.0.0.1/$MERCHANT_PORT', self.wait.call_args.args[-1])
        self.assertEqual(self.removed(), ['serve', 'migrate', 'db'])

    def test_failed_or_incomplete_migration_never_serves(self):
        for self.status, self.versions in [('1', self.versions), ('0', '1\n2\n3\n4\n5\n7')]:
            self.calls.clear()
            with self.assertRaises(ValueError):
                gate.smoke('image')
            self.assertEqual(self.removed(), ['migrate', 'db'])

    def test_early_exit_and_unreachable_listener_fail_and_cleanup(self):
        self.logs = ''
        with self.assertRaisesRegex(ValueError, 'exited early'):
            gate.smoke('image')
        self.assertEqual(self.removed(), ['serve', 'migrate', 'db'])
        self.calls.clear()
        self.logs = 'merchant-ready categories=3'
        self.wait.side_effect = [None, TimeoutError()]
        with self.assertRaises(TimeoutError):
            gate.smoke('image')
        self.assertEqual(self.removed(), ['serve', 'migrate', 'db'])

    def test_wrong_runtime_never_passes(self):
        for change in (dict(Image='other'), dict(Mounts=['bind']), dict(HostConfig=dict(NetworkMode='bridge')),
                       dict(Config=dict(User='0')), dict(State=dict(Pid=42, Running=False))):
            with self.subTest(change=change), patch.dict(self.runtime, change), self.assertRaises(ValueError):
                gate.smoke('image')
        for self.processes in ('42 0 java', '42 10001 bash\n43 10001 java'):
            with self.subTest(processes=self.processes), self.assertRaises(ValueError):
                gate.smoke('image')
