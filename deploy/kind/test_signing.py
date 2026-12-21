"""Offline command-boundary tests. The runner exercises the actual registry and binary."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import signing

REPO = '127.0.0.1:5555/nm/payment'
DIGEST = 'sha256:' + 'a' * 64
REF = REPO + '@' + DIGEST
ARGS = ('payment', 'b' * 40, 'c' * 64)


@contextmanager
def fake_runner():
    def command(argv, **opts):
        if argv[1] == 'generate-key-pair':
            (opts['cwd'] / (argv[-1] + '.pub')).write_text(argv[-1])
        return SimpleNamespace(returncode=0, stdout=output, stderr='')

    output = json.dumps([dict(critical={'image': {'docker-manifest-digest': DIGEST},
                                        'identity': {'docker-reference': REPO}},
                              optional=signing.claims(REF, *ARGS))])
    with patch('signing.install', side_effect=lambda directory: directory / 'cosign'), \
            patch('signing.subprocess.run', side_effect=command) as run, signing.session() as signer:
        yield signer, run


class SigningTests(unittest.TestCase):
    def test_binary_mismatch(self):
        with tempfile.TemporaryDirectory() as temp, patch('signing.subprocess.run'):
            (Path(temp) / 'cosign').write_bytes(b'corrupt')
            with self.assertRaisesRegex(RuntimeError, 'Unexpected Cosign'):
                signing.install(Path(temp))

    def test_scope(self):
        for ref in (REF.replace('127.0.0.1', 'ghcr.io'), REF.replace('5555', '65536'),
                    REPO + ':latest', REF.replace('payment', 'trade'), REF[:-1]):
            with self.subTest(ref=ref), self.assertRaises(RuntimeError):
                signing.claims(ref, *ARGS)

    def test_session_isolation_and_error_cleanup(self):
        with self.assertRaisesRegex(RuntimeError, 'Lab public key changed'), \
                patch.dict(os.environ, COSIGN_REPOSITORY='external'), fake_runner() as (signer, run):
            directory = signer.exe.parent
            evidence = signer.sign(REF, *ARGS)
            self.assertNotIn(signer.password, json.dumps(evidence))
            sign, verify = run.call_args_list[-2:]
            self.assertIn('--tlog-upload=false', sign.args[0])
            self.assertIn('--offline', verify.args[0])
            self.assertIn('--insecure-ignore-tlog', verify.args[0])
            self.assertNotIn('COSIGN_PASSWORD', verify.kwargs['env'])
            for call in (sign, verify):
                self.assertNotIn('COSIGN_REPOSITORY', call.kwargs['env'])
                self.assertEqual(REF, call.args[0][-1])
                for key, value in signing.claims(REF, *ARGS).items():
                    self.assertIn(f'{key}={value}', call.args[0])
            (directory / 'trusted.pub').write_text('substituted')
            signer.verify(REF, *ARGS)
        self.assertFalse(directory.exists())

    def test_payload_and_negative_controls(self):
        with fake_runner() as (signer, run):
            with self.assertRaisesRegex(RuntimeError, 'payload mismatch'):
                signer.verify(REF[:-1] + '0', *ARGS)
            with self.assertRaisesRegex(RuntimeError, 'Expected Cosign rejection'):
                signer.negatives(REF, *ARGS)
            run.side_effect = None
            run.return_value = SimpleNamespace(returncode=1, stderr='connection refused')
            with self.assertRaisesRegex(RuntimeError, 'Expected Cosign rejection'):
                signer.unsigned(REF, *ARGS)
            run.return_value.stderr = 'no signatures found'
            self.assertEqual('no signatures found', signer.unsigned(REF, *ARGS))
