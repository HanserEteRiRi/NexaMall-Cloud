"""Offline allow-list checks for both halves of generated NetworkPolicies."""
import os
import unittest

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
from network import APPS, INFRA, PORT, ROUTES, policies


def endpoint(identity):
    ns, app, role = identity
    return ns, tuple(sorted(dict(app=app, **({'role': role} if role else {})).items()))


DNS = ('kube-system', (('k8s-app', 'kube-dns'),))


class RouteTests(unittest.TestCase):
    def setUp(self):
        self.allowed = {'Ingress': set(), 'Egress': set()}
        self.denied = set()
        for policy in policies():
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

    def test_default_deny_both_namespaces(self):
        self.assertEqual(self.denied, {'mall', 'infra'})

    def test_exact_routes_in_both_directions(self):
        expected = {(endpoint(src), endpoint(dst), 'TCP', PORT[dst])
                    for src, targets in ROUTES.items() for dst in targets}
        self.assertEqual(self.allowed['Ingress'], expected)
        self.assertEqual({r for r in self.allowed['Egress'] if r[1] != DNS}, expected)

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
