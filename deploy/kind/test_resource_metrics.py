"""Offline tests. No cluster, registry, or shell required."""
import hashlib
import json
import os
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import resource_metrics as rm


class ResourceMetricsTests(unittest.TestCase):
    def test_refuses_non_lab_and_low_memory(self):
        with patch.object(rm, 'lab') as lab:
            lab.require = rm_require
            lab.single_node.return_value = False
            for operation in (rm.install, rm.cpu):
                with self.assertRaisesRegex(RuntimeError, 'single-node'):
                    operation()
            lab.owned.assert_not_called()
            lab.single_node.return_value = True
            lab.owned.return_value = {'control': 'id'}
            lab.preflight.side_effect = RuntimeError('low memory')
            with self.assertRaisesRegex(RuntimeError, 'low memory'):
                rm.install()
            lab.k.assert_not_called()
            lab.run.assert_not_called()

    def test_quantities_and_selector(self):
        def sample(name, *values):
            return dict(metadata=dict(name=name, namespace='mall'),
                        containers=[dict(usage=dict(cpu=q)) for q in values])
        data = dict(items=[sample('trade-api-one', '2500000n', '1250u'),
                           sample('trade-api-two', '20m', '0.1', '1'),
                           sample('trade-worker-three', '10m'), sample('trade-api-empty')])
        with patch.object(rm.lab, 'single_node', return_value=True), patch.object(rm.lab, 'owned'), \
                patch.object(rm.lab, 'k', return_value=json.dumps(data)) as k:
            self.assertEqual(rm.cpu(), {'trade-api-one': 3.75, 'trade-api-two': 1120.})
            self.assertIn('/namespaces/mall/pods?labelSelector=app%3Dtrade%2Crole%3Dapi', k.call_args.args[2])
            k.side_effect = RuntimeError('ServiceUnavailable')
            self.assertEqual(rm.cpu(), {})
            k.side_effect = RuntimeError('Forbidden')
            with self.assertRaisesRegex(RuntimeError, 'Forbidden'):
                rm.cpu()
        with self.assertRaisesRegex(RuntimeError, 'quantity'):
            rm.millicores('100Mi')

    def test_scoped_policy(self):
        policy = rm.policy('172.18.0.2', '10.96.0.1')
        self.assertEqual(policy['metadata']['namespace'], 'kube-system')
        spec = policy['spec']
        self.assertEqual(spec['podSelector']['matchLabels'], {'k8s-app': 'metrics-server'})
        self.assertEqual(spec['ingress'][0]['from'], [{'ipBlock': {'cidr': '172.18.0.2/32'}}])
        self.assertEqual([(rule['to'][0]['ipBlock']['cidr'], [p['port'] for p in rule['ports']])
                          for rule in spec['egress']], [('172.18.0.2/32', [6443, 10250]), ('10.96.0.1/32', [443])])

    def test_pinned_release_and_lab_overrides(self):
        fixture = ('\n---\n'.join(['name: system:aggregated-metrics-reader'] + ['document'] * 7 + [
            f"""        image: {rm.IMAGE}
        imagePullPolicy: IfNotPresent
        - --kubelet-preferred-address-types=InternalIP,ExternalIP,Hostname
        resources:
      priorityClassName: system-cluster-critical
      - emptyDir: {{}}
"""])).encode()
        with self.assertRaisesRegex(RuntimeError, 'manifest'):
            rm.manifest(fixture)
        with patch.object(rm, 'SHA', hashlib.sha256(fixture).hexdigest()):
            result = rm.manifest(fixture)
        self.assertIn('imagePullPolicy: Never', result)
        self.assertIn('--kubelet-insecure-tls', result)
        self.assertNotIn('cluster-critical', result)
        self.assertNotIn('aggregated-metrics-reader', result)

    def test_image_mismatch_stops_before_install(self):
        with patch.object(rm, 'lab') as lab, patch.object(rm, 'manifest'):
            lab.require = rm_require
            lab.owned.return_value = {'control': 'id'}
            lab.k.return_value = ''
            lab.get.side_effect = [dict(status=dict(addresses=[dict(type='InternalIP', address='172.18.0.2')])),
                                   dict(spec=dict(clusterIP='10.96.0.1'))]
            lab.run.side_effect = [b'fixture', 'id', '[{"RepoDigests":["untrusted"]}]']
            with self.assertRaisesRegex(RuntimeError, 'Unverified'):
                rm.install()
            lab.load_images.assert_not_called()
            lab.apply.assert_not_called()


rm_require = rm.lab.require
