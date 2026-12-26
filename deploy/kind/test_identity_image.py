"""M7-A image gate fixtures. No Docker daemon, database or network required."""
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
import identity_image as gate
sys.path.pop(0)


class IdentityImageTests(unittest.TestCase):
    def setUp(self):
        self.image = dict(id='local', revision='revision', name='test')
        self.project = dict(name='nexamall', version='1')
        self.parts = {key: '1' for key in gate.DEPS}
        props = [dict(name='aquasecurity:trivy:ImageID', value='local'),
                 dict(name='aquasecurity:trivy:Labels:org.opencontainers.image.revision', value='revision')]
        self.doc = dict(bomFormat='CycloneDX', metadata=dict(component=dict(properties=props)),
                        components=[dict(name=k, version='1') for k in (*gate.DEPS, 'libc6')])

    def check(self):
        return gate.check_bom(self.image, self.project, self.parts, self.doc)

    def test_identity_does_not_need_grpc_or_old_services(self):
        self.assertEqual(self.check()['spring-security-crypto'], '1')
        self.doc['components'].append(dict(name='trade-service', version='1'))
        with self.assertRaises(ValueError):
            self.check()

    def test_both_sboms_must_identify_service_and_dependency_versions(self):
        for key in gate.DEPS:
            with self.subTest(key=key), patch.dict(self.parts, {key: 'other'}), self.assertRaises(ValueError):
                self.check()
        self.doc['components'].pop(2)
        with self.assertRaises(ValueError):
            self.check()

    def test_unrelated_image_or_revision_rejected(self):
        for key in ('id', 'revision'):
            with self.subTest(key=key), patch.dict(self.image, {key: 'other'}), self.assertRaises(ValueError):
                self.check()

    def test_baseline_is_version_specific_and_deduplicated_with_sources(self):
        old = dict(VulnerabilityID='CVE-2026-136270', PkgName='libc6', InstalledVersion='2.43-2ubuntu2.7',
                   FixedVersion='2.43-2ubuntu2.8', Severity='HIGH')
        reports = {'trade': {'Results': [{'Vulnerabilities': [old]}]},
                   'identity': {'Results': [{'Vulnerabilities': [
                       old, dict(old, InstalledVersion='new'), dict(old, Severity='LOW')]}]}}
        rows = gate.high_delta(reports)
        self.assertEqual([(v['in_m6_e'], v['sources']) for v in rows],
                         [(True, ['identity', 'trade']), (False, ['identity'])])

    def test_identity_critical_still_blocks_after_original_gate_passes(self):
        scanner = {key: dict(NextUpdate='2099-01-01T00:00:00Z') for key in ('JavaDB', 'VulnerabilityDB')}
        result = dict(Results=[{'Class': 'lang-pkgs'}, {'Class': 'os-pkgs'}])
        files = {'gate.json': dict(status='passed', scanner=scanner),
                 'identity.cdx.json': self.doc}
        for source in (*gate.SERVICES, 'java'):
            files[source + '-scan.json'] = result
            files['gate.json'][source] = gate.assess(result)
        critical = dict(VulnerabilityID='sample', Severity='CRITICAL', FixedVersion='2')
        files['identity-scan.json'] = dict(Metadata=dict(ImageID='local'), Results=[
            {'Class': 'lang-pkgs', 'Vulnerabilities': [critical]}, {'Class': 'os-pkgs'}])
        with patch.object(gate, 'run', return_value=json.dumps(scanner)), patch.object(gate, 'trivy'), \
                patch.object(gate, 'read', side_effect=lambda path: files[path.name]), \
                patch.object(gate, 'bom', return_value=(self.project, self.parts)), \
                patch.object(gate, 'high_delta', return_value=[]), self.assertRaisesRegex(ValueError, 'critical'):
            gate.scan_identity(self.image, {})

    def test_gateway_requires_webflux_and_rejects_database_or_service_implementations(self):
        parts = dict.fromkeys(gate.GATEWAY_DEPS, "1")
        items = self.doc['components'] = [dict(name=k, version='1') for k in (*parts, 'libc6')]
        args = self.image, self.project, parts, self.doc, 'gateway'
        self.assertEqual(gate.check_bom(*args)['spring-webflux'], '1')
        for name in ('postgresql', 'identity-service', 'trade-service', 'spring-webmvc'):
            items.append(dict(name=name, version='1'))
            with self.assertRaises(ValueError):
                gate.check_bom(*args)
            items.pop()
        items.remove(dict(name='spring-cloud-gateway-server-webflux', version='1'))
        with self.assertRaises(ValueError):
            gate.check_bom(*args)

    def test_new_version_is_outside_m7_b_even_for_same_identifier(self):
        row = gate.read(gate.ROOT / 'docs/evidence/m7-b/summary.json')['gate']['high'][0]
        vuln = dict(VulnerabilityID=row['vulnerability'], PkgName=row['component'],
                    InstalledVersion=row['installed'], FixedVersion=row['fixed'], Severity='HIGH')
        sample = {'Results': [{'Vulnerabilities': [vuln, dict(vuln, InstalledVersion='next')]}]}
        rows = gate.high_delta({'gateway': sample, 'java': sample})
        self.assertEqual(sorted(v['in_m7_b'] for v in rows), [False, True])
        self.assertEqual(len(rows), 2)

    def test_merchant_requires_its_own_persistence_and_excludes_other_applications(self):
        parts = dict.fromkeys(gate.MERCHANT_DEPS, '1')
        items = self.doc['components'] = [dict(name=k, version='1') for k in (*parts, 'libc6')]
        args = self.image, self.project, parts, self.doc, 'merchant'
        self.assertEqual(gate.check_bom(*args)['mybatis-plus-core'], '1')
        for name in ('identity-service', 'gateway-service', 'trade-service'):
            items.append(dict(name=name, version='1'))
            with self.assertRaises(ValueError):
                gate.check_bom(*args)
            items.pop()
        items.remove(dict(name='postgresql', version='1'))
        with self.assertRaises(ValueError):
            gate.check_bom(*args)

    def test_merchant_high_compared_to_four_part_m7_c_key_across_sources(self):
        row = gate.read(gate.ROOT / 'docs/evidence/m7-c/summary.json')['gate']['high'][0]
        vuln = dict(VulnerabilityID=row['vulnerability'], PkgName=row['component'],
                    InstalledVersion=row['installed'], FixedVersion=row['fixed'], Severity='HIGH')
        report = {'Results': [{'Vulnerabilities': [vuln, dict(vuln, FixedVersion='next')]}]}
        rows = gate.high_delta({'merchant': report, 'java': report})
        self.assertEqual(sorted(v['in_m7_c'] for v in rows), [False, True])
        self.assertTrue(all(v['sources'] == ['java', 'merchant'] for v in rows))

    def test_incomplete_identity_upgrade_stops_before_serve(self):
        with patch.object(gate, 'container', side_effect=['db', '']) as launch, \
                patch.object(gate, 'run', return_value='8'), patch.object(gate.subprocess, 'run'), \
                patch.object(gate, 'wait_for'), self.assertRaisesRegex(ValueError, 'Incomplete migration'):
            gate.smoke('local')
        self.assertEqual(launch.call_count, 2)

    def test_failed_health_probe_removes_containers_and_keeps_credentials_separate(self):
        with patch.object(gate, 'container', side_effect=['db', '', 'api']) as launch, \
                patch.object(gate, 'run', return_value='9') as run, patch.object(gate.subprocess, 'run'), \
                patch.object(gate, 'wait_for', side_effect=[None, TimeoutError]), self.assertRaises(TimeoutError):
            gate.smoke('local')
        db, migration, api = (call.args for call in launch.call_args_list)
        self.assertEqual(db[0], 'none')
        self.assertEqual(migration[:2], api[:2])
        self.assertEqual(api[:2], ('container:db', 'local'))
        self.assertEqual(migration[2]['SPRING_DATASOURCE_USERNAME'], 'identity_migrate')
        self.assertEqual(api[2]['SPRING_DATASOURCE_USERNAME'], 'identity_app')
        self.assertNotIn('IDENTITY_MODE', api[2])
        self.assertNotEqual(migration[2]['SPRING_DATASOURCE_PASSWORD'], api[2]['SPRING_DATASOURCE_PASSWORD'])
        self.assertEqual([call.args[-1] for call in run.call_args_list if call.args[1] == 'rm'], ['api', 'db'])
