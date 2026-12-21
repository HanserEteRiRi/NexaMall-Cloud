"""One fixed trade JVM, two long-lived channels, 12 read-only Find calls per sample."""
from datetime import datetime
import re
import time

from lab import APPS, get, k, owned, preflight, require, wait_for
from migrate import REV, verify_images
from releases import CHART, helm
import resident


def upgrade(service, *values):
    preflight()
    verify_images(nodes=True)
    require(not any(re.search(r'(^|,)revision=', value) for value in values),
            'Pass NM_REVISION, not a revision override')
    helm('upgrade', service, CHART, '--wait', '--timeout', '3m', '--set-string', 'revision=' + REV,
         *[arg for value in values for arg in ('--set', value)])
    for value in values:
        key, number = value.split('=', 1)
        if key in ('api.replicas', 'worker.replicas') and int(number) > 0:
            k('-n', APPS, 'rollout', 'status', 'deploy/' + service + '-' + key.split('.')[0], '--timeout=120s')
    print('Installed', service, values, flush=True)


def ready():
    slices = get('endpointslices', APPS, '-l', 'kubernetes.io/service-name=inventory-headless')
    return {e['targetRef']['name']: e['addresses'][0] for s in slices['items']
            for e in s['endpoints'] if e['conditions'].get('ready') and not e['conditions'].get('terminating')}


def sample(post, target):
    result = post('/probe', dict(target=target))
    match = re.fullmatch(r'trace=([a-f0-9-]+) errors=(\d+)', result)
    require(match, result)
    return match[1], int(match[2])


def stamp(s):
    return datetime.fromisoformat(s.replace('Z', '+00:00')).timestamp()


def observe(post, step, size, before, mutation):
    preflight()
    start = time.time()
    mutation()
    previous = set(before)
    errors = runs = 0
    traces = set()
    while time.time() - start < 160:
        trace, failed = sample(post, 'headless')
        traces.add(trace)
        runs += 1
        errors += failed
        pods = ready()
        if len(pods) == size and (step != 'roll' or not previous.intersection(pods)) and (
                step != 'exit' or set(pods) != previous):
            counts, first = {}, {}
            for name, address in pods.items():
                pod = get('pod/' + name)
                require(pod['status']['podIP'] == address, 'EndpointSlice address mismatch')
                when = next(c['lastTransitionTime'] for c in pod['status']['conditions']
                            if c['type'] == 'Ready' and c['status'] == 'True')
                logs = k('-n', APPS, 'logs', name, '--timestamps', private=True)
                found = re.findall(r'(?m)^(\S+) .*inventory-rpc trace=([0-9a-f-]+) method=Find', logs)
                counts[name] = sum(t == trace for _, t in found)
                times = [stamp(at) for at, t in found if t in traces]
                if times and name not in previous:
                    first[name] = (when, round(min(times) - stamp(when), 3))
            if all(counts.values()) and sum(counts.values()) == 12 and not failed:
                print('C.6', step, 'readyIPs', pods, 'readyUTC/first_s', first, 'elapsed_s',
                      round(time.time() - start, 3), 'headless', counts, 'calls', runs * 12, 'errors', errors)
                control, failed = sample(post, 'cluster')
                pinned = {name: k('-n', APPS, 'logs', name, private=True).count(
                    'inventory-rpc trace=' + control + ' method=Find') for name in pods}
                print('ClusterIP', pinned, 'errors', failed)
                require(sum(pinned.values()) == 12 and max(pinned.values()) == 12 and not failed,
                        'Expected a single backend for the established ClusterIP connection')
                return pods
        time.sleep(1)
    raise RuntimeError(f'{step}: no complete sample, calls={runs*12} errors={errors} endpoints={ready()}')


def verify():
    owned()
    require(get('svc/inventory-headless')['spec']['clusterIP'] == 'None', 'Expected headless service')
    upgrade('trade', 'api.replicas=1')
    upgrade('inventory', 'server.replicas=2')
    with resident.client() as post:
        def api():
            pod, = get('pods', APPS, '-l', 'app=trade,role=api')['items']
            return pod['metadata']['uid'], pod['status']['containerStatuses'][0]['restartCount']

        source = api()
        two = observe(post, 'two', 2, {}, lambda: None)
        four = observe(post, 'scale', 4, two, lambda: k('-n', APPS, 'scale', 'deploy/inventory', '--replicas=4'))
        after = observe(post, 'exit', 4, four, lambda: k('-n', APPS, 'delete', 'pod', sorted(four)[0], '--wait=false'))
        observe(post, 'roll', 4, after, lambda: k('-n', APPS, 'rollout', 'restart', 'deploy/inventory'))
        require(api() == source, 'Trade API restarted')
        print('C.6 fixed trade client', source)
    upgrade('inventory', 'server.replicas=1')
    wait_for(lambda: len(ready()) == 1, 'Scale-down failed')
    upgrade('payment', 'worker.replicas=1')
    upgrade('trade', 'api.replicas=1', 'worker.replicas=1')
    resident.verify()


if __name__ == '__main__':
    verify()
