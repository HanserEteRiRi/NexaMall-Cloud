import os
import json
import unittest
from unittest.mock import Mock, patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import oci
import verified


class VerifiedTest(unittest.TestCase):
    def setUp(self):
        self.version = 'b' * 40
        self.report = dict(revision=self.version, origins={s: dict(config=s) for s in verified.SERVICES},
                           images={s: dict(id=s) for s in verified.SERVICES})
        self.output = Mock()
        self.output.__truediv__ = Mock(return_value=self.output)
        self.output.read_bytes.return_value = oci.encode(self.report)
        registry = Mock()
        registry.check.side_effect = lambda s, rev, item: ('ref' if item == {'config': s} else
                                                         verified.require(False, 'unapproved digest'))
        signer = Mock()
        signer.negatives.return_value = {}
        with patch('delivery_gate.verify'), patch('migrate.REV', self.version):
            self.bundle = verified.Bundle(registry, signer, self.report, self.output)

    def test_replaced_approval_stops_before_helm(self):
        self.report['revision'] = oci.BASE
        with patch('releases.helm') as helm, patch('lab.headroom', return_value=10):
            with self.assertRaisesRegex(RuntimeError, 'Approval changed'):
                self.bundle.deploy('payment')
            helm.assert_not_called()

    def test_failed_verification_never_installs(self):
        self.bundle.signer.verify.side_effect = RuntimeError('invalid signature')
        with patch('releases.helm') as helm, patch('lab.headroom', return_value=10):
            with self.assertRaisesRegex(RuntimeError, 'invalid signature'):
                self.bundle.deploy('payment')
            helm.assert_not_called()

    def test_rendered_command_substitution(self):
        with patch('lab.single_node', return_value=True), patch('verified.nodes', return_value=[]), patch('lab.headroom', return_value=10), patch(
                'releases.helm', return_value='image: ref\n' * 3 + '"image": "other"') as helm:
            with self.assertRaisesRegex(RuntimeError, 'Unsafe Helm'):
                self.bundle.deploy('payment')
            self.assertEqual(helm.call_count, 1)
            self.assertEqual(helm.call_args.args[0], 'template')

    def test_node_config_and_repo_digest(self):
        for config, ref in (('changed', 'ref'), ('id', 'changed')):
            with patch('verified.run', return_value=json.dumps(dict(status=dict(id=config, repoDigests=[ref])))):
                with self.assertRaisesRegex(RuntimeError, 'Node image mismatch'):
                    verified.inspect('node', 'ref', 'id')

    def test_async_cri_registration(self):
        ready = dict(id='config', repoDigests=['ref'])
        replies = [dict(images=[]), dict(images=[ready]), dict(status=ready)]
        with patch('verified.run', side_effect=list(map(json.dumps, replies))), patch('lab.time.sleep'):
            self.assertEqual(verified.registered('node', 'ref', 'config')['config'], 'config')
        with patch('verified.run', return_value=json.dumps(dict(images=[ready]))), self.assertRaises(RuntimeError):
            verified.registered('node', 'ref', 'other')
