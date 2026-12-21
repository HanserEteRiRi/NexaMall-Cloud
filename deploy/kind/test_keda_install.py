"""Pure offline checks for KEDA preflight, rendering and network scope."""
import json
import os
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
from lab import require
import keda_install as keda


class KedaTests(unittest.TestCase):
    def test_refuses_non_ci_and_existing_installation(self):
        with patch.object(keda, 'lab') as lab:
            lab.require = require
            lab.single_node.return_value = False
            with self.assertRaisesRegex(RuntimeError, 'single-node'):
                keda.install()
            lab.owned.assert_not_called()
            lab.single_node.return_value = True
            lab.owned.return_value = {'node': 'id'}
            lab.k.return_value = 'namespace/keda'
            with self.assertRaisesRegex(RuntimeError, 'Existing'):
                keda.install()
            lab.preflight.assert_called_once()
            lab.run.assert_not_called()
            lab.apply.assert_not_called()

    def test_release_checks_reject_drift(self):
        with self.assertRaisesRegex(RuntimeError, 'digest'):
            keda.check_chart(b'untrusted')
        rendered = ''.join(f"""
          image: "{image}"
          imagePullPolicy: Never
            - name: WATCH_NAMESPACE
              value: "mall"
            - name: KEDA_RESTRICT_SECRET_ACCESS
              value: "true"
""" for image in keda.IMAGES)
        keda.check_rendered(rendered)
        for original, replacement in [('Never', 'Always'), ('"mall"', '""'), ('"true"', '"false"'),
                                      ('ghcr.io', 'other.invalid')]:
            with self.subTest(original=original), self.assertRaises(RuntimeError):
                keda.check_rendered(rendered.replace(original, replacement, 1))
        with self.assertRaises(RuntimeError):
            keda.check_rendered(rendered + 'kind: CloudEventSource\n')

    def test_network_routes(self):
        default, operator, adapter = keda.policies('172.18.0.2', '10.96.0.1')
        self.assertEqual(default['spec'], dict(podSelector={}, policyTypes=['Ingress', 'Egress']))
        for policy in (operator, adapter):
            self.assertEqual(policy['metadata']['namespace'], 'keda')
            for direction in policy['spec']['egress']:
                self.assertTrue(direction['to'])
                self.assertTrue(direction['ports'])
        self.assertEqual(operator['spec']['podSelector']['matchLabels'], keda.OPERATOR)
        self.assertEqual(operator['spec']['egress'][-1]['to'], [keda.peer('infra', {'app': 'kafka'})])
        self.assertEqual(operator['spec']['egress'][-1]['ports'], [dict(port=9092)])
        self.assertNotIn('9092', json.dumps(adapter))
        self.assertEqual(adapter['spec']['egress'][-1]['to'], [keda.peer('keda', keda.OPERATOR)])
        self.assertEqual(operator['spec']['ingress'][0]['from'], [keda.peer('keda', keda.ADAPTER)])

    def test_no_pull_under_pressure_and_no_import_of_unverified_sources(self):
        with patch.object(keda, 'lab') as lab:
            lab.require = require
            lab.preflight.side_effect = RuntimeError('memory')
            with self.assertRaisesRegex(RuntimeError, 'memory'):
                keda.preload()
            lab.run.assert_not_called()
            lab.preflight.side_effect = None
            lab.run.side_effect = ['', '[{"RepoDigests":["wrong-repository"]}]']
            with self.assertRaisesRegex(RuntimeError, 'digest'):
                keda.preload()
            lab.load_images.assert_not_called()
