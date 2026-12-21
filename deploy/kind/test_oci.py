import os
from pathlib import Path
import tempfile
import tarfile
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import approval
import oci


class RegistryTest(unittest.TestCase):
    def test_offline_destinations(self):
        gh = 'ghcr.io/hansereteriri/nexamall-cloud'
        p = dict(contents='read', packages='write')
        self.assertEqual(oci.layout(gh, 'trade', oci.BASE, p), gh + '/trade:' + oci.BASE)
        for target, permissions in ((gh, dict(contents='read')), (gh + '-other', p),
                                    (gh, dict(p, actions='write')), ('127.0.0.1:5500/nm', p),
                                    ('127.0.0.1:65536/nm', dict(contents='read'))):
            with self.assertRaises(RuntimeError):
                oci.layout(target, 'trade', oci.BASE, permissions)

    def test_config_and_tag(self):
        registry = oci.Registry(5000)
        tag = registry.tag('trade', oci.BASE)
        config = 'sha256:' + 'a' * 64
        doc = oci.normalize(dict(schemaVersion=2, mediaType=oci.DOCKER, layers=[],
                                 config=dict(mediaType='application/vnd.docker.container.image.v1+json',
                                             digest=config)))
        manifest = oci.digest(oci.encode(doc))
        ref = tag.split('/trade')[0] + '/trade@' + manifest
        item = dict(ref=ref, manifest=manifest, config=config, tag=tag)
        with patch.object(registry, 'request', return_value=(manifest, doc)):
            self.assertEqual(ref, registry.check('trade', oci.BASE, item))
            for key in item:
                with self.assertRaises(RuntimeError):
                    registry.check('trade', oci.BASE, dict(item, **{key: 'changed'}))

    def test_replacement_before_push(self):
        with patch('oci.run', return_value='another') as run, self.assertRaisesRegex(RuntimeError, 'Replaced'):
            oci.Registry(5000).stage('trade', dict(name='nexamall/trade:' + oci.BASE,
                                                   revision=oci.BASE, id='tested'), oci.BASE)
        self.assertEqual(run.call_count, 1)

    def test_no_arbitrary_checkout(self):
        with patch('migrate.REV', 'f' * 40), patch('delivery_gate.clean'), self.assertRaises(RuntimeError):
            with approval.checkout('e' * 40):
                self.fail()

    def test_cleanup_registry_on_error(self):
        calls = []

        def run(*args, **kw):
            calls.append(args)
            op = args[1]
            if op == 'run':
                return 'owner'
            if op == 'port':
                return '0.0.0.0:5512'
            if op == 'inspect':
                return '/' + calls[1][4]
            return ''

        with patch.dict(os.environ, GITHUB_ACTIONS='true'), patch('lab.preflight'), patch('oci.run', run):
            with self.assertRaisesRegex(RuntimeError, 'private'):
                with oci.temporary():
                    self.fail()
        self.assertIn(('docker', 'rm', '-fv', 'owner'), calls)

    def test_archive_rechecks_all_blobs(self):
        registry = oci.Registry(5100)
        tag = registry.tag('trade', oci.BASE)
        config, layer = b'config', b'compressed layer'
        desc = lambda b: dict(digest=oci.digest(b), size=len(b))
        doc = dict(schemaVersion=2, mediaType=oci.OCI, config=desc(config), layers=[desc(layer)])
        manifest = oci.digest(oci.encode(doc))
        ref = tag.rsplit(':', 1)[0] + '@' + manifest
        item = dict(tag=tag, config=oci.digest(config), manifest=manifest, ref=ref)
        with tempfile.TemporaryDirectory() as tmp, patch.object(registry, 'request', return_value=(manifest, doc)):
            path = Path(tmp) / 'oci.tar'
            with patch.object(registry, 'blob', side_effect=[config, layer]):
                self.assertEqual(registry.archive(path, 'trade', oci.BASE, item), ref)
            with tarfile.open(path) as tar:
                self.assertEqual(len(tar.getmembers()), 5)
                self.assertIn(tag.encode(), tar.extractfile('index.json').read())
            with patch.object(registry, 'blob', side_effect=[config, layer[::-1]]), self.assertRaises(RuntimeError):
                registry.archive(Path(tmp) / 'bad.tar', 'trade', oci.BASE, item)
