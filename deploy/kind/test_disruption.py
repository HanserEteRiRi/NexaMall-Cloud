"""Offline safety and evidence checks for the two inventory experiments."""
from contextlib import ExitStack
import os
import threading
import unittest
from unittest.mock import Mock, patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import disruption as d


class DisruptionTests(unittest.TestCase):
    def setUp(self):
        self.pods = dict(a=dict(uid='old', node=d.VICTIM), b=dict(uid='live', node=d.DATA + '2'))
        self.fixed = {name: dict(node=d.DATA) for name in ('api', 'postgres', 'kafka')}
        self.report = dict(timeline={}, before=self.pods, victim='a', survivor='b',
                           node_before=dict(uid='worker'), polls=[])
        self.ctx = ExitStack()
        self.addCleanup(self.ctx.close)

    def mock(self, name, **opts):
        return self.ctx.enter_context(patch('disruption.' + name, **opts))

    def test_refuse_unsafe_layout(self):
        self.assertEqual('a', d.choose(5, self.fixed, self.pods))
        for name in self.fixed:
            with self.subTest(name=name), self.assertRaises(RuntimeError):
                d.choose(5, {**self.fixed, name: dict(node=d.VICTIM)}, self.pods)
        self.pods['b']['node'] = d.VICTIM
        with self.assertRaises(RuntimeError):
            d.choose(5, self.fixed, self.pods)

    def test_refuse_other_workloads_or_storage(self):
        pod = dict(metadata=dict(uid='old'), spec={}, status=dict(phase='Running'))
        for pods in [[pod, pod], [dict(pod, spec=dict(volumes=[dict(persistentVolumeClaim={})]))]]:
            with patch.object(d, 'get', side_effect=[dict(items=pods), dict(items=[])]), self.assertRaises(RuntimeError):
                d.dedicated('old')

    def node_fixture(self, restart_id):
        self.ctx.enter_context(patch.dict(os.environ, GITHUB_ACTIONS='true', NM_TOPOLOGY='multi'))
        self.mock('lab.owned', side_effect=[{d.VICTIM: 'a' * 64}, {d.VICTIM: restart_id}])
        self.mock('get')
        self.mock('identity', return_value=self.pods['a'])
        self.mock('dedicated')
        self.mock('node_status', return_value=dict(uid='worker', ready='True'))
        self.mock('running', side_effect=[True, False, False, True])
        return self.mock('lab.run'), self.mock('k')

    def test_restore_same_worker_on_exception(self):
        run, k = self.node_fixture('a' * 64)
        with self.assertRaisesRegex(RuntimeError, 'business failed'), d.inject(5, 'a', self.pods['a'], self.report):
            raise RuntimeError('business failed')
        self.assertEqual([('docker', 'stop', '--time', '5', 'a' * 64), ('docker', 'start', 'a' * 64)],
                         [call.args for call in run.call_args_list])
        self.assertEqual('wait', k.call_args.args[0])

    def test_never_restart_a_replacement_container(self):
        run, k = self.node_fixture('b' * 64)
        with self.assertRaisesRegex(RuntimeError, 'different container'), d.inject(5, 'a', self.pods['a'], self.report):
            pass
        self.assertEqual(1, run.call_count)
        k.assert_not_called()

    def test_require_node_loss_and_replacement(self):
        live = dict(b=dict(uid='live'))
        after = dict(**live, c=dict(uid='new'))
        self.mock('endpoints', side_effect=[live, after])
        self.mock('get', return_value=dict(items=[dict(metadata=dict(name='c', uid='new'),
                                                      spec=dict(nodeName=d.DATA + '2'))]))
        self.mock('node_status', return_value=dict(uid='worker', ready='True'))
        stop = threading.Event()
        with patch.object(stop, 'wait'), self.assertRaisesRegex(RuntimeError, 'degradation'):
            d.watch(5, self.report, stop)

    def test_replacement_on_live_worker(self):
        live = dict(b=dict(uid='live'))
        after = dict(**live, c=dict(uid='new'))
        self.mock('endpoints', side_effect=[live, after])
        self.mock('get', return_value=dict(items=[dict(metadata=dict(name='c', uid='new'),
                                                      spec=dict(nodeName=d.DATA + '2'))]))
        self.mock('node_status', return_value=dict(uid='worker', ready='Unknown'))
        pods = dict(b=self.pods['b'], c=dict(uid='new', node=d.DATA + '2'))
        self.mock('backends', return_value=pods)
        stop = threading.Event()
        with patch.object(stop, 'wait'):
            self.assertEqual(pods, d.watch(5, self.report, stop))
        self.assertEqual(2, len(self.report['polls']))
        self.assertEqual(d.DATA + '2', self.report['scheduled']['node'])

    def test_reject_balanced_claim_when_only_survivor_gets_traffic(self):
        self.mock('balance.sample', side_effect=[('one', 0), ('two', 0)])
        counts = [('one', 12), ('one', 0), ('two', 8), ('two', 4)]
        self.mock('k', side_effect=[f'inventory-rpc trace={trace} method=Find ' * n for trace, n in counts])
        self.mock('time.sleep')
        samples = []
        d.traffic(Mock(), ['b', 'c'], samples)
        self.assertEqual([dict(b=12, c=0), dict(b=8, c=4)], [s['hits'] for s in samples])

    def test_unknown_outcome_needs_read_only_recovery_before_replay(self):
        purchase = 'a' * 36
        o = Mock(times=dict(submit=[dict(reply=f'purchase={purchase} status=PREPARING')]))
        o.submit.side_effect = [RuntimeError('preparing'), purchase]
        o.request.return_value = f'purchase={purchase} status=AWAITING_PAYMENT'
        d.submit(o)
        self.assertEqual(['submit', 'request', 'submit'], [c[0] for c in o.method_calls])
        o.request.assert_called_once_with('query')
