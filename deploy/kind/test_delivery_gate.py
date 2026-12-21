"""Offline fixtures. No Git, Maven, Docker or network activity."""
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

import delivery_gate as gate

SHA = 'a' * 40
OTHER = 'b' * 40


class DeliveryGateTests(unittest.TestCase):
    def put(self, name, obj):
        (self.output / name).write_text(json.dumps(obj), encoding='utf-8')

    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.output = Path(tmp.name)
        images, runtime, coverage = {}, {}, {}
        summary = dict(status='passed')
        parts = [dict(name=n, version='1') for n in
                 ('spring-boot', 'grpc-core', 'libc6', *(s + '-service' for s in gate.SERVICES))]
        for i, name in enumerate(('java', *gate.SERVICES)):
            root = dict(name='nexamall', version='1')
            high = dict(VulnerabilityID='fixture', PkgName='sample', InstalledVersion='1',
                        FixedVersion='2', Severity='HIGH')
            result = dict(Results=[dict(Class='lang-pkgs', Vulnerabilities=[high])])
            summary[name] = dict(severity=dict(HIGH=1), fixable=dict(HIGH=1), blocking=[])
            filename = 'java.json'
            if i:
                image_id = 'sha256:' + str(i) * 64
                image = dict(name=f'nexamall/{name}:{SHA}', id=image_id, dirty=False, revision=SHA,
                             platform='linux/amd64', bases=['builder@' + image_id, 'runtime@' + image_id])
                self.put(name + '.json', image)
                images[name] = image
                runtime[name] = dict(image_id=image_id, uid=10001, pid1='java', mounts=[], sigterm_exit=143)
                coverage[name] = dict(child_lines=1)
                root['properties'] = [
                    dict(name='aquasecurity:trivy:ImageID', value=image_id),
                    dict(name='aquasecurity:trivy:Labels:org.opencontainers.image.revision', value=SHA)]
                result['Metadata'] = dict(ImageID=image_id)
                result['Results'].append(dict(Class='os-pkgs'))
                summary[name].update(image_id=image_id, revision=SHA)
                filename = name + '.cdx.json'
            else:
                result['Results'][0]['Vulnerabilities'].append(dict(high, PkgName='test-only'))
                summary[name].update(severity=dict(HIGH=2), fixable=dict(HIGH=2))
            self.put(filename, dict(bomFormat='CycloneDX', metadata=dict(component=root), components=parts))
            self.put(name + '-scan.json', result)
        self.put('gate.json', summary)
        self.put('runtime.json', dict(tag=SHA, services=runtime))
        self.put('coverage.json', coverage)
        tests = dict(revision=SHA, java=69, python=55, quality='passed', inspection='passed',
                     compose=dict.fromkeys(gate.SCENARIOS, 'passed'))
        self.put('tests.json', tests)
        ids = [f"Image {s} id={im['id']} mounts=0" for s, im in images.items()]
        for scenario, marker in gate.SCENARIOS.items():
            text = '\n'.join(['Isolated Compose host JARs=0', *ids, marker])
            (self.output / (scenario + '.txt')).write_text(text, encoding='utf-8')
        self.report = dict(revision=SHA, images=images, checksums=gate.checksums(self.output), tests=tests,
                           fixable_high=gate.findings(self.output, images, SHA))

    def test_runtime_high_first(self):
        gate.verify(self.report, SHA, self.output)
        self.assertEqual({v['component']: v['priority'] for v in self.report['fixable_high']},
                         {'sample': 'P1', 'test-only': 'P2'})

    def test_wrong_or_dirty_checkout(self):
        for outputs in ([OTHER], [SHA, ' M Dockerfile']):
            with patch('subprocess.check_output', side_effect=outputs), self.assertRaises(ValueError):
                gate.build(self.output, SHA, self.output)

    def test_mixed_revision_and_image_substitution(self):
        image = self.report['images']['trade']
        for key, value in (('revision', OTHER), ('id', 'sha256:' + 'f' * 64), ('dirty', True)):
            with patch.dict(image, {key: value}), self.assertRaisesRegex(ValueError, 'Image mismatch'):
                gate.verify(self.report, SHA, self.output)
        with self.assertRaisesRegex(ValueError, 'Wrong revision'):
            gate.verify(self.report, OTHER, self.output)

    def test_changed_and_missing_evidence(self):
        path = self.output / 'payment-scan.json'
        self.put(path.name, {})
        with self.assertRaisesRegex(ValueError, 'Evidence changed'):
            gate.verify(self.report, SHA, self.output)
        path.unlink()
        self.report['checksums'].pop(path.name)
        with self.assertRaisesRegex(ValueError, 'Missing evidence'):
            gate.verify(self.report, SHA, self.output)

    def test_recomputed_hashes_do_not_override_scan_policy(self):
        path = self.output / 'payment-scan.json'
        for mode in ('critical', 'incomplete', 'failed', 'substitution'):
            result = gate.read(path)
            name = path.name
            if mode == 'critical':
                result['Results'][0]['Vulnerabilities'][0]['Severity'] = 'CRITICAL'
            elif mode == 'incomplete':
                result['Results'] = []
            elif mode == 'failed':
                name, result = 'gate.json', dict(status='incomplete')
            else:
                result['Metadata']['ImageID'] = 'sha256:' + 'f' * 64
            original = (self.output / name).read_bytes()
            self.put(name, result)
            self.report['checksums'] = gate.checksums(self.output)
            with self.subTest(mode=mode), self.assertRaises(ValueError):
                gate.verify(self.report, SHA, self.output)
            (self.output / name).write_bytes(original)
