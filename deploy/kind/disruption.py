"""Inventory disruptions. Never delete a Pod to simulate a node failure."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import json
import os
import re
import threading
import time

import balance
import lab
from lab import APPS, INFRA, get, k, require
from settlement import Order, now

DATA = lab.NAME + '-worker'
VICTIM = DATA + '3'
LIMIT = 210


def identity(pod):
    status = pod['status']
    container, = status['containerStatuses']
    require(container['ready'] and not pod['metadata'].get('deletionTimestamp'), 'Expected a ready Pod')
    return dict(uid=pod['metadata']['uid'], node=pod['spec']['nodeName'], ip=status['podIP'],
                restarts=container['restartCount'], container=container['containerID'])


def stationary():
    api, = get('pods', APPS, '-l', 'app=trade,role=api')['items']
    return dict(api=identity(api), postgres=identity(get('pod/postgres-0', INFRA)),
                kafka=identity(get('pod/kafka-0', INFRA)))


def endpoints():
    slices = get('endpointslices', APPS, '-l', 'kubernetes.io/service-name=inventory-headless')
    return {e['targetRef']['name']: dict(uid=e['targetRef']['uid'], ip=e['addresses'][0])
            for s in slices['items'] for e in s.get('endpoints') or []
            if e['conditions'].get('ready') and not e['conditions'].get('terminating')}


def backends(ready):
    result = {name: identity(get('pod/' + name)) for name in ready}
    require(all(endpoint.items() <= result[name].items() for name, endpoint in ready.items()),
            'EndpointSlice and inventory identities disagree')
    return result


def choose(case, fixed, pods):
    require(len(pods) == 2 and len({p['uid'] for p in pods.values()}) == 2,
            'Expected exactly two distinct inventory servers')
    if case == 4:
        return sorted(pods)[0]
    require(case == 5 and all(p['node'] == DATA for p in fixed.values()), 'Unsafe node layout')
    require({p['node'] for p in pods.values()} == {DATA + '2', VICTIM}, 'Inventory must be spread')
    return next(name for name, p in pods.items() if p['node'] == VICTIM)


def node_status():
    resource = get('node/' + VICTIM)
    condition, = [c for c in resource['status']['conditions'] if c['type'] == 'Ready']
    return dict(uid=resource['metadata']['uid'], ready=condition['status'],
                transition=condition['lastTransitionTime'], reason=condition['reason'])


def running(container):
    return lab.run('docker', 'inspect', '--format', '{{.State.Running}}', container, timeout=15) == 'true'


def dedicated(uid):
    active = [pod for ns in (APPS, INFRA)
              for pod in get('pods', ns, '--field-selector', 'spec.nodeName=' + VICTIM)['items']
              if pod['status']['phase'] not in ('Succeeded', 'Failed')]
    require(len(active) == 1 and active[0]['metadata']['uid'] == uid and
            all('persistentVolumeClaim' not in volume for volume in active[0]['spec'].get('volumes', [])),
            'Victim worker must host only the selected stateless inventory server')


@contextmanager
def inject(case, name, pod, report):
    ids = lab.owned()
    require(os.environ.get('GITHUB_ACTIONS') == 'true' and
            ((case == 4 and lab.single_node()) or (case == 5 and not lab.single_node())),
            'Wrong disposable runner topology')
    require(identity(get('pod/' + name)) == pod, 'Inventory changed before injection')
    t = report['timeline']
    if case == 4:
        t['inject_ms'] = now()
        k('-n', APPS, 'delete', 'pod', name, '--wait=false', timeout=20)
        t['delete_accepted_ms'] = now()
        yield
        return

    dedicated(pod['uid'])
    container = ids[VICTIM]
    initial = report['node_before'] = node_status()
    require(pod['node'] == VICTIM and re.fullmatch('[0-9a-f]{64}', container)
            and initial['ready'] == 'True' and running(container), 'Invalid or offline kind worker')
    t['inject_ms'] = now()
    try:
        lab.run('docker', 'stop', '--time', '5', container, timeout=30)
        require(not running(container), 'Worker did not stop')
        t['stopped_ms'] = now()
        yield
        require(not running(container), 'Worker restarted during experiment')
    finally:
        require(lab.owned().get(VICTIM) == container, 'Cannot restart a different container')
        t['restart_ms'] = now()
        if not running(container):
            lab.run('docker', 'start', container, timeout=45)
        k('wait', 'node/' + VICTIM, '--for=condition=Ready', '--timeout=180s', timeout=190)
        restored = report['node_after'] = node_status()
        require(running(container) and restored['uid'] == initial['uid'] and restored['ready'] == 'True',
                'Original worker not restored')
        t['node_restored_ms'] = now()


def watch(case, report, stop):
    """Poll independently of potentially slow RPC deadlines. Retain observation bounds."""
    before, victim, survivor = report['before'], report['victim'], report['survivor']
    t = report['timeline']
    deadline = time.monotonic() + LIMIT
    while not stop.is_set() and time.monotonic() < deadline:
        row = dict(start_ms=now())
        if case == 5:
            node = row['node'] = node_status()
            require(node['uid'] == report['node_before']['uid'], 'Worker replaced')
            if node['ready'] in ('Unknown', 'False'):
                t.setdefault('node_unready_ms', now())
        ready = row['endpoints'] = endpoints()
        require(survivor in ready and ready[survivor].items() <= before[survivor].items(),
                'Lost original surviving endpoint')
        if set(ready) == {survivor}:
            t.setdefault('single_endpoint_ms', now())
        for p in get('pods', APPS, '-l', 'app=inventory,role=server')['items']:
            name = p['metadata']['name']
            target = p['spec'].get('nodeName')
            if name not in before and target:
                replacement = dict(name=name, uid=p['metadata']['uid'], node=target)
                require(report.setdefault('scheduled', replacement) == replacement,
                        'Unexpected extra replacement')
                t.setdefault('scheduled_ms', now())
        row['end_ms'] = now()
        report['polls'].append(row)
        if victim not in ready and len(ready) == 2 and 'scheduled' in report:
            t['two_endpoints_ms'] = row['end_ms']
            require('single_endpoint_ms' in t and (case == 4 or 'node_unready_ms' in t),
                    'Missing observed degradation')
            after = backends(ready)
            replacement = report['scheduled']
            new = after[replacement['name']]
            require(after[survivor] == before[survivor] and new['uid'] == replacement['uid']
                    and new['uid'] not in {p['uid'] for p in before.values()}
                    and new['node'] == replacement['node']
                    and (case == 4 or new['node'] == DATA + '2'), 'No valid replacement')
            return after
        stop.wait(1)
    raise RuntimeError('Inventory replacement timeout')


def traffic(post, names, samples, timeout=90):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        row = dict(start_ms=now())
        trace, errors = balance.sample(post, 'headless')
        row.update(end_ms=now(), trace=trace, errors=errors, calls=12)
        hits = row['hits'] = {name: k('-n', APPS, 'logs', name, private=True, timeout=15).count(
            'inventory-rpc trace=' + trace + ' method=Find ') for name in names}
        samples.append(row)
        if not errors and min(hits.values()) > 0 and sum(hits.values()) == 12:
            return row['end_ms']
        time.sleep(1)
    raise RuntimeError('No complete headless RPC sample for ' + str(names))


def submit(o):
    """Poll an unknown outcome without using a repeated submit to advance the saga."""
    try:
        o.submit()
    except RuntimeError:
        reply = o.times['submit'][-1].get('reply', '')
        match = re.fullmatch(r'purchase=([0-9a-f-]{36}) status=PREPARING', reply)
        if not match:
            raise
        o.purchase = match[1]
        lab.wait_for(lambda: o.request('query') == f'purchase={o.purchase} status=AWAITING_PAYMENT',
                     'No automatic reservation recovery', 120)
    o.submit()


def run(case: int, o: Order):
    lab.owned()
    lab.preflight()
    require(get('svc/inventory-headless')['spec']['clusterIP'] == 'None' and
            get('deploy/inventory')['spec']['replicas'] == 2, 'Expected two headless servers')
    fixed = stationary()
    before = backends(endpoints())
    victim = choose(case, fixed, before)
    survivor, = set(before) - {victim}
    t = {}
    report = dict(case=case, timeline=t, fixed=fixed, before=before, victim=victim, survivor=survivor,
                  baseline=[], degraded=[], recovered=[], polls=[])
    try:
        t['baseline_ms'] = traffic(o.post, before, report['baseline'])
        require(stationary() == fixed and backends(endpoints()) == before,
                'Baseline changed before injection')
        with inject(case, victim, before[victim], report):
            stop = threading.Event()
            with ThreadPoolExecutor(max_workers=1) as pool:
                watcher = pool.submit(watch, case, report, stop)
                try:
                    t['survivor_success_ms'] = traffic(o.post, [survivor], report['degraded'])
                    submit(o)
                    after = report['after'] = watcher.result(timeout=LIMIT)
                    require(t['survivor_success_ms'] <= t['two_endpoints_ms'],
                            'No successful survivor sample before replacement')
                finally:
                    stop.set()
            t['balanced_ms'] = traffic(o.post, after, report['recovered'])
            require(stationary() == fixed, 'Trade client, database or broker restarted')
            o.pay()
            o.paid()
            o.notify()
            o.confirmed()
            o.refund()
            o.refunded()
            o.settled()
            report['order'] = o.verify()
            t['verified_ms'] = now()
        require(stationary() == fixed and backends(endpoints()) == after, 'Unexpected final identities')
        return report
    except Exception:
        print('Disruption failed', json.dumps({k: v for k, v in report.items() if k != 'order'}), flush=True)
        raise
