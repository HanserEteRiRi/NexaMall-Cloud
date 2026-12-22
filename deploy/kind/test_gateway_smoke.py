"""Offline checks for the isolated gateway image probe."""
import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
import gateway_smoke as gate
sys.path.pop(0)


class GatewaySmokeTests(unittest.TestCase):
    def setUp(self):
        self.runtime = dict(Image='image', Mounts=[], State=dict(Pid=42, Running=True),
                            Config=dict(User='10001:10001'), HostConfig=dict(NetworkMode='none'))
        self.processes = '42 10001 java'
        self.failure = None
        self.calls = []
        self.enterContext(patch.object(gate, 'credentials', return_value=('public', b'archive')))
        self.enterContext(patch.object(gate, 'docker', side_effect=self.invoke))

    def invoke(self, op, *args, **options):
        self.calls.append((op, *args))
        if op == self.failure:
            raise TimeoutError(op)
        if op == 'create':
            self.assertEqual(options['env']['IDENTITY_PUBLIC_KEY'], 'public')
            return 'cid'
        if op == 'cp':
            self.assertEqual(options, dict(input=b'archive'))
        if op == 'inspect':
            return json.dumps([self.runtime])
        if op == 'top':
            return self.processes

    def test_archive_only_contains_gateway_credentials(self):
        with tempfile.TemporaryDirectory() as tmp:
            for name in ('root.key', 'identity.key', 'ca.pem', 'cert.pem', 'key.pem'):
                (Path(tmp) / name).write_bytes(name.encode())
            with tarfile.open(fileobj=io.BytesIO(gate.bundle(Path(tmp)))) as tar:
                self.assertEqual(tar.getnames(), ['gateway-tls', 'gateway-tls/ca.pem',
                                                  'gateway-tls/cert.pem', 'gateway-tls/key.pem'])
                for item in tar:
                    self.assertEqual((item.uid, item.gid), (10001, 10001))
                    self.assertEqual(item.mode, 0o700 if item.isdir() else 0o400)
                    if item.isfile():
                        self.assertEqual(tar.extractfile(item).read(), Path(item.name).name.encode())

    def test_loopback_only_and_redacted_report(self):
        self.assertEqual(gate.smoke('image'), dict(uid=10001, pid1='java', mounts=[], network='none',
                                                  buyer_status=401, submit=404))
        self.assertEqual(self.calls[:4], [
            ('create', '--pull=never', '--network', 'none', '-e', 'NM_TLS_DIR=/gateway-tls',
             '-e', 'IDENTITY_PUBLIC_KEY', 'image'),
            ('cp', '-a', '-', 'cid:/'), ('start', 'cid'), ('exec', 'cid', 'bash', '-ec', gate.PROBE)])
        self.assertIn('probe /api/buyer/status 401', gate.PROBE)
        self.assertIn('probe /submit 404', gate.PROBE)
        self.assertEqual(self.calls[-1], ('rm', '-fv', 'cid'))

    def test_failed_steps_remove_only_created_container_and_cleanup_errors_propagate(self):
        for op in ('create', 'cp', 'start', 'exec', 'inspect', 'top', 'rm'):
            with self.subTest(op=op):
                self.calls.clear()
                self.failure = op
                with self.assertRaisesRegex(TimeoutError, op):
                    gate.smoke('image')
                self.assertEqual(self.calls[-1][0], 'create' if op == 'create' else 'rm')

    def test_runtime_drift_rejected_and_removed(self):
        for change in (dict(Image='other'), dict(Mounts=['bind']), dict(HostConfig=dict(NetworkMode='bridge')),
                       dict(Config=dict(User='0')), dict(State=dict(Pid=42, Running=False))):
            with self.subTest(change=change), patch.dict(self.runtime, change):
                self.calls.clear()
                with self.assertRaises(ValueError):
                    gate.smoke('image')
                self.assertEqual(self.calls[-1], ('rm', '-fv', 'cid'))

    def test_java_must_be_non_root_and_pid_one(self):
        for self.processes in ('42 0 java', '42 10001 bash\n43 10001 java'):
            with self.subTest(processes=self.processes), self.assertRaises(ValueError):
                gate.smoke('image')
