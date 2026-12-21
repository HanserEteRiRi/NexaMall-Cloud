"""Pay with one key across a rejected update and an atomic readiness rollback."""
from concurrent.futures import ThreadPoolExecutor
import json
from threading import Event
import time

import expand
import releases
import sampling
from lab import APPS, get, k, require
from settlement import Order, now


def current():
    pods = get('pods', APPS, '-l', 'app=payment,role=server')['items']
    endpoints = get('endpointslices', APPS, '-l', 'kubernetes.io/service-name=payment')['items']
    return dict(at_ms=now(), pods=[dict(uid=p['metadata']['uid'], ref=p['spec']['containers'][0]['image'],
                ready=any(c['ready'] for c in p['status'].get('containerStatuses', [])),
                imageID=next((c.get('imageID') for c in p['status'].get('containerStatuses', [])), None))
                for p in pods], ready=[e['targetRef']['uid'] for s in endpoints for e in s['endpoints']
                                      if e['conditions'].get('ready')])


def traffic(stop, rows, order):
    while not stop.is_set():
        row = dict(start_ms=now())
        start = time.monotonic_ns()
        try:
            order.pay()
            row['result'] = 'ok'
        except RuntimeError as exc:
            row['result'] = 'failed'
            unknown = f'Payment mismatch payment-result purchase={order.purchase} attempt={order.attempt} status=UNKNOWN'
            if str(exc) == unknown:
                row['result'] = 'unknown'
            elif not str(exc).startswith('kubectl failed'):
                raise
        finally:
            row.update(elapsed_ns=time.monotonic_ns()-start, end_ms=now())
            rows.append(row)
        row.update(current())
        stop.wait(1)


def assert_rollback(before, after, statuses, old, deployed):
    expected = dict(before, payment=before['payment'] + 2)
    require(after == expected and statuses[-2:] == ['failed', 'deployed'] and deployed == old,
            'Automatic rollback failed or another release changed')


def wait_restored(previous, result):
    # Atomic Helm can return while a single worker with maxUnavailable=1 is still starting.
    for name in ('payment', 'payment-worker'):
        ref = 'deployment/' + name
        k('-n', APPS, 'rollout', 'status', ref, '--timeout=150s', timeout=160)
        deployment = get(ref)
        spec = deployment['spec']
        status = deployment['status']
        require(spec['template']['spec']['containers'][0]['image'] == previous and
                status.get('observedGeneration') == deployment['metadata']['generation'] and
                status.get('updatedReplicas') == status.get('availableReplicas') == spec['replicas'] == 1,
                'Rollback incomplete for ' + name)
        result[name + '_restored_ms'] = now()


def change(candidate, old, order, result, bad):
    previous = old.ref('payment')
    proposed = candidate.ref('payment')
    result.update(before=expand.revisions(), payment=[], started_ms=now())
    stop = Event()
    with ThreadPoolExecutor(max_workers=1) as pool:
        watcher = pool.submit(traffic, stop, result['payment'], order)
        try:
            try:
                candidate.deploy('payment', unready=bad)
            except RuntimeError as exc:
                if not bad or 'rolled back' not in str(exc) or not any(
                        x in str(exc) for x in ('deadline exceeded', 'timed out')):
                    raise
                result['rollback_detected_ms'] = now()
                wait_restored(previous, result)
        finally:
            stop.set()
            watcher.result()
    result.update(after=expand.revisions(), finished_ms=now(), snapshot=current())
    result['history'] = [dict(revision=r['revision'], status=r['status']) for r in
                         json.loads(releases.helm('history', 'payment', '-o', 'json'))]
    rows = result['payment']
    result['summary'] = sampling.summarize(rows)
    require(len(rows) >= 2 and result['summary']['ok'] and result['snapshot']['ready'],
            'No payment traffic or ready endpoint')
    if bad:
        result['overlap'] = [r['at_ms'] for r in rows if any(
            p['ref'] == previous and p['ready'] and p['uid'] in r['ready'] for p in r['pods']) and any(
            p['ref'] == proposed and not p['ready'] and p['imageID'] for p in r['pods'])]
        require(result['overlap'] and not any(p['ready'] and p['ref'] == proposed
                                              for r in rows for p in r['pods']), 'Readiness fault not observed')
        deployed = get('deploy/payment')['spec']['template']['spec']['containers'][0]['image']
        assert_rollback(result['before'], result['after'], [r['status'] for r in result['history']],
                        previous, deployed)
        old.ref('payment')
        old.audit('payment', hook=candidate)
    else:
        result['overlap'] = [r['at_ms'] for r in rows if {previous, proposed} <= {
            p['ref'] for p in r['pods'] if p['ready'] and p['uid'] in r['ready']}]
        require(result['overlap'], 'Did not observe both healthy payment versions')
        require(result['after'] == dict(result['before'], payment=result['before']['payment'] + 1),
                'Unexpected release changes')
    order.pay()


def finish(order):
    order.submit()
    order.pay()
    order.paid()
    order.notify()
    order.confirmed()
    order.refund()
    order.refunded()
    order.settled()
    return order.verify()


def run(old, candidate, post, total, evidence):
    control = Order(1, total, post, old.command)
    evidence['old'] = control.run()
    evidence['migration'] = expand.run(old, candidate, control)
    # Replace the client and channel before creating the in-flight payment.
    for service in ('inventory', 'channel', 'trade'):
        candidate.deploy(service)
    order = Order(2, total, post, candidate.command)
    order.submit()
    order.pay()
    before = expand.revisions()
    prior = current()
    candidate.moved(lambda: candidate.deploy('payment'))
    require(expand.revisions() == before and current()['ready'] == prior['ready'], 'Rejected rollout mutated release')
    order.pay()
    evidence['rejected'] = dict(revisions=before, serving=prior, replay=order.attempt)
    rollback = evidence['rollback'] = {}
    with sampling.window(rollback.setdefault('monitor', {}), post):
        change(candidate, old, order, rollback, True)
        rollback['order'] = finish(order)
    evidence['newOnOld'] = Order(3, total, post, candidate.command).run()
    evidence['incremental'] = expand.after_rollback(evidence['migration']['expanded'], 3)
    normal = evidence['normal'] = {}
    order = Order(4, total, post, candidate.command)
    order.submit()
    order.pay()
    with sampling.window(normal.setdefault('monitor', {}), post):
        change(candidate, old, order, normal, False)
        normal['order'] = finish(order)
