import json
import os
import unittest

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import observe


class ObserveTests(unittest.TestCase):
    def test_discovery_tracks_only_live_ready_targets_and_real_replica_changes(self):
        def pod(name, role, ready):
            return dict(metadata=dict(name=name, labels=dict(app='trade', role=role)),
                        spec=dict(containers=[dict(resources=dict(limits=dict(cpu='500m', memory='640Mi')))]),
                        status=dict(podIP='10.0.0.1', conditions=[dict(type='Ready', status=str(ready))],
                                    containerStatuses=[dict(restartCount=2)]))
        pods = [pod('a', 'api', True), pod('b', 'api', False), pod('c', 'command', True)]
        changes = {}
        sample = observe.sample(pods, {'trade-api': 2}, changes)
        self.assertEqual([dict(targets=['10.0.0.1:9464'], labels=dict(app='trade', pod='a'))], sample['targets'])
        for name, value in [('ready', 1), ('replicas', 2), ('cpu_limit_cores', 0.5),
                            ('memory_limit_bytes', 640 * 1048576), ('restarts', 4), ('scale_changes_total', 0)]:
            self.assertIn('nm_lab_' + name + '{service="trade",role="api"} ' + str(value) + '\n', sample['metrics'])
        sample = observe.sample([], {'trade-api': 1}, changes)
        self.assertIn('nm_lab_scale_changes_total{service="trade",role="api"} 1\n', sample['metrics'])

    def test_dashboard_contract(self):
        files = sorted((observe.CHART / 'dashboards').glob('*.json'))
        self.assertEqual(len(files), 5)
        for file in files:
            dashboard = json.loads(file.read_text(encoding='utf-8'))
            self.assertEqual(dashboard['uid'], file.stem)
            self.assertTrue(dashboard['panels'])
            for panel in dashboard['panels']:
                self.assertTrue(panel['fieldConfig']['defaults']['unit'])
                self.assertTrue(all(t['expr'] for t in panel['targets']))

    def test_otlp_only_from_service_roles(self):
        policies = {p['metadata']['name']: p['spec'] for p in observe.policies()}
        targets = policies['receive-otlp']['ingress'][0]['from']
        self.assertEqual(len(targets), 6)
        self.assertNotIn('command', str(targets))
        self.assertNotIn('8001', str(policies))
