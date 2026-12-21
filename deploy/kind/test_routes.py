"""Offline allow-list checks for both halves of generated NetworkPolicies."""
import json
import os
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import resident
import metrics
from network import APPS, INFRA, PORT, ROUTES, hostname, observe_policies, policies


def endpoint(identity):
    ns, app, role = identity
    return ns, tuple(sorted(dict(app=app, **({'role': role} if role else {})).items()))


DNS = ('kube-system', (('k8s-app', 'kube-dns'),))
COLLECTOR = endpoint(('observe', 'prometheus', ''))
METRICS = {(COLLECTOR, endpoint(('mall', app, role)), 'TCP', 9464)
           for app, role in (('inventory', 'server'), ('payment', 'server'), ('channel', 'server'),
                             ('trade', 'api'), ('trade', 'worker'), ('payment', 'worker'))}


class RouteTests(unittest.TestCase):
    def setUp(self):
        self.allowed = {'Ingress': set(), 'Egress': set()}
        self.denied = set()
        for policy in (*policies(), *observe_policies()):
            self.assertEqual(policy['kind'], 'NetworkPolicy')
            ns = policy['metadata']['namespace']
            spec = policy['spec']
            if spec['podSelector'] == {}:
                self.assertCountEqual(spec['policyTypes'], ['Ingress', 'Egress'])
                self.assertFalse(spec.get('ingress'))
                self.assertFalse(spec.get('egress'))
                self.denied.add(ns)
                continue
            local = ns, self.selector(spec['podSelector'])
            for direction, field in [('Ingress', 'from'), ('Egress', 'to')]:
                rules = spec.get(direction.lower(), [])
                self.assertEqual(bool(rules), direction in spec['policyTypes'])
                for rule in rules:
                    # Missing/empty peers or ports would allow unrestricted traffic.
                    self.assertTrue(rule[field])
                    self.assertTrue(rule['ports'])
                    for peer in rule[field]:
                        self.assertEqual(set(peer), {'namespaceSelector', 'podSelector'})
                        ((key, namespace),) = self.selector(peer['namespaceSelector'])
                        self.assertEqual(key, 'kubernetes.io/metadata.name')
                        remote = namespace, self.selector(peer['podSelector'])
                        route = (remote, local) if field == 'from' else (local, remote)
                        for port in rule['ports']:
                            self.assertEqual(set(port), {'protocol', 'port'})
                            self.allowed[direction].add((*route, port['protocol'], port['port']))

    def selector(self, selector):
        self.assertEqual(set(selector), {'matchLabels'})
        self.assertTrue(selector['matchLabels'])
        return tuple(sorted(selector['matchLabels'].items()))

    def test_default_deny_all_namespaces(self):
        self.assertEqual(self.denied, {'mall', 'infra', 'observe'})
        self.assertFalse(any(p['metadata']['namespace'] == 'observe' for p in policies()))

    def test_unique_policy_names(self):
        keys = [(p['metadata']['namespace'], p['metadata']['name']) for p in (*policies(), *observe_policies())]
        self.assertEqual(len(keys), len(set(keys)))

    def test_resident_roles_and_database_probes(self):
        api = (APPS, 'trade', 'api')
        client = (APPS, 'client', 'test')
        self.assertEqual(hostname(api), 'trade-api.mall.svc.cluster.local')
        db = (endpoint((INFRA, 'postgres', '')), 5432)
        inventory = (endpoint((APPS, 'inventory', 'server')), 9090)
        payment = (endpoint((APPS, 'payment', 'server')), 9091)
        kafka = (endpoint((INFRA, 'kafka', '')), 9092)
        expected = {
            api: {db, inventory, payment},
            (APPS, 'trade', 'worker'): {db, inventory, payment, kafka},
            (APPS, 'payment', 'worker'): {db, kafka},
            client: {(endpoint(api), 9080)},
            **{(APPS, name, ''): {db} for name in ('trade-api', 'trade-worker', 'payment-worker')},
        }
        for direction, routes in self.allowed.items():
            for identity, targets in expected.items():
                with self.subTest(direction=direction, source=identity):
                    self.assertEqual({(dst, protocol, port) for src, dst, protocol, port in routes
                                      if src == endpoint(identity) and dst != DNS},
                                     {(dst, 'TCP', port) for dst, port in targets})
            self.assertEqual({(src, protocol, port) for src, dst, protocol, port in routes
                              if dst == endpoint(api)}, {(endpoint(client), 'TCP', 9080), (COLLECTOR, 'TCP', 9464)})

    def test_management_port_only_from_observe_prometheus(self):
        for routes in self.allowed.values():
            self.assertEqual({r for r in routes if r[3] == 9464 or r[0] == COLLECTOR}, METRICS)
            for _, dst, *_ in METRICS:
                for source in (('observe', 'verify', ''), ('mall', 'prometheus', ''), ('infra', 'prometheus', '')):
                    self.assertNotIn((endpoint(source), dst, 'TCP', 9464), routes)

    def test_scrape_requires_role_and_runtime_metrics(self):
        samples = [f'{name}{{role="worker",service="trade"}} 1'
                   for name in ('jvm_memory_used_bytes', 'jvm_threads_live_threads',
                                'process_cpu_usage', 'hikaricp_connections_active')]
        self.assertEqual(metrics.validate('\n'.join(samples), 'trade', 'worker'), 4)
        with self.assertRaisesRegex(RuntimeError, 'incorrect'):
            metrics.validate('\n'.join(samples), 'trade', 'api')
        with self.assertRaisesRegex(RuntimeError, 'missing hikaricp'):
            metrics.validate('\n'.join(samples[:-1]), 'trade', 'worker')

    def test_scraper_is_tokenless_and_removed_on_failure(self):
        with patch('metrics.apply') as apply, patch('metrics.k', side_effect=[
                'pod/scrape', '', 'metric 1', RuntimeError('failed'), '']) as k:
            with self.assertRaisesRegex(RuntimeError, 'failed'), metrics.scraper() as scrape:
                self.assertEqual(scrape('10.0.0.1'), 'metric 1')
                scrape('10.0.0.2')
        self.assertEqual([call.args[0]['kind'] for call in apply.call_args_list],
                         ['Namespace', 'NetworkPolicy', 'ServiceAccount'])
        pod = json.loads(k.call_args_list[0].kwargs['data'])
        self.assertEqual(pod['metadata']['namespace'], 'observe')
        self.assertEqual(pod['metadata']['labels'], {'app': 'prometheus'})
        self.assertIs(pod['spec']['automountServiceAccountToken'], False)
        self.assertFalse(pod['spec'].get('volumes'))
        self.assertEqual(k.call_args_list[2].args[-1], 'http://10.0.0.1:9464/actuator/prometheus')
        self.assertEqual(k.call_args_list[-1].args[:4], ('-n', 'observe', 'delete', 'pod/scrape'))

    def test_client_reuses_ready_pod_and_cleans_up_after_failure(self):
        with patch('resident.k', side_effect=['pod/client', '', 'ok', RuntimeError('failed'), '']) as k:
            with self.assertRaisesRegex(RuntimeError, 'failed'), resident.client() as post:
                self.assertEqual(post('/query', {'key': 'a+b'}), 'ok')
                post('/pay', 'buyer=7')
        self.assertEqual([call.args[2] for call in k.call_args_list], ['create', 'wait', 'exec', 'exec', 'delete'])
        for call in k.call_args_list[1:]:
            self.assertIn('pod/client', call.args)
        self.assertEqual(k.call_args_list[2].args[-2:], ('key=a%2Bb', 'http://trade-api:9080/query'))
        self.assertEqual(k.call_args_list[3].args[-2:], ('buyer=7', 'http://trade-api:9080/pay'))

    def test_exact_routes_in_both_directions(self):
        expected = {(endpoint(src), endpoint(dst), 'TCP', PORT[dst])
                    for src, targets in ROUTES.items() for dst in targets}
        self.assertEqual(self.allowed['Ingress'], expected | METRICS)
        self.assertEqual({r for r in self.allowed['Egress'] if r[1] != DNS}, expected | METRICS)

    def test_dns_only_to_core_dns(self):
        expected = {(endpoint(src), DNS, protocol, 53)
                    for src in ROUTES for protocol in ('UDP', 'TCP')}
        self.assertEqual({r for r in self.allowed['Egress'] if r[1] == DNS}, expected)

    def test_fixed_boundaries(self):
        trade = endpoint((APPS, 'trade', 'command'))
        payment = endpoint((APPS, 'payment', 'server'))
        db = endpoint((INFRA, 'postgres', ''))
        for direction, routes in self.allowed.items():
            with self.subTest(direction=direction):
                self.assertIn((trade, payment, 'TCP', 9091), routes)
                self.assertIn((trade, db, 'TCP', 5432), routes)
                self.assertNotIn((trade, payment, 'UDP', 9091), routes)
                self.assertNotIn((trade, payment, 'TCP', 9092), routes)
                self.assertNotIn(((INFRA, trade[1]), db, 'TCP', 5432), routes)
                self.assertNotIn((trade, (APPS, db[1]), 'TCP', 5432), routes)
                self.assertNotIn((trade, endpoint((APPS, 'channel', 'server')), 'TCP', 9092), routes)
                for ns in (APPS, INFRA):
                    verify = endpoint((ns, 'verify', ''))
                    self.assertFalse(any(src == verify and dst != DNS for src, dst, *_ in routes))
