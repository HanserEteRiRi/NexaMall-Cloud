"""Independent Helm releases and explicit bounded command Jobs."""
import base64
import json
import secrets
import sys
import time

from identity import roles

from lab import (APPS, CONFIG, INFRA, NAME, ROOT, SERVICES, get, headroom, k,
                 owned, require, run, wait_for)
from migrate import REV, runner, verify_images

CHART = str(ROOT / 'deploy/chart')
SERVERS = ('inventory', 'channel', 'payment')


def helm(*args):
    return run('helm', '--kubeconfig', CONFIG, '--kube-context', 'kind-' + NAME,
               '-n', APPS, *args, timeout=300)


def deploy(service, rollout=''):
    verify_images(nodes=True)
    require(headroom() >= 8, 'Pause before Helm deployment: low memory')
    print('Upgrading', service, flush=True)
    helm('upgrade', '--install', service, CHART, '--wait', '--timeout', '3m',
         '--set-string', 'revision=' + REV, '--set-string', 'rollout=' + rollout)


def install():
    verify_images(nodes=True)
    runner()
    helm('lint', CHART, '--strict', '--set-string', 'revision=' + REV)
    for service in (*SERVERS, 'trade'):
        rendered = helm('template', service, CHART, '--set-string', 'revision=' + REV)
        require('kind: Secret' not in rendered and 'pg-admin' not in rendered and
                service + '-migrate' in rendered, 'Unsafe or missing migration template')
        deploy(service)
    print(helm('list', '--short'))


def server(service):
    pods = get('pods', APPS, '-l', f'app={service},role=server')['items']
    active = [p for p in pods if not p['metadata'].get('deletionTimestamp')]
    require(len(active) == 1, 'Expected one active ' + service + ' Pod')
    return active[0]


def identity(pod):
    return pod['metadata']['uid'], pod['status']['containerStatuses'][0]['restartCount']


def snapshot():
    return {**{name: identity(server(name)) for name in SERVERS},
            **{name: identity(get('pod/' + name, INFRA)) for name in ('postgres-0', 'kafka-0')},
            'trade': get('cm/trade-command')['metadata']['uid']}


def audit():
    sensitive = set()
    for service in SERVICES:
        for role in roles(service):
            encoded = get('secret/' + service + '-' + role)['data']['password']
            sensitive.update((encoded, base64.b64decode(encoded).decode()))
    for service in SERVICES:
        manifest = helm('get', 'all', service)
        require(not any(x in manifest for x in sensitive), 'Sensitive Helm history')
        if service == 'trade':
            continue
        pod = server(service)
        spec = pod['spec']
        c = spec['containers'][0]
        sc = c['securityContext']
        require(spec['serviceAccountName'] == service + '-app' and
                not spec['automountServiceAccountToken'] and sc['readOnlyRootFilesystem'] and
                not sc['allowPrivilegeEscalation'] and 'ALL' in sc['capabilities']['drop'] and
                all(p in c for p in ('startupProbe', 'readinessProbe', 'livenessProbe')) and
                pod['status']['containerStatuses'][0]['started'] and
                pod['status']['containerStatuses'][0]['ready'] and
                '-migrate' not in json.dumps(spec) and 'pg-admin' not in json.dumps(spec),
                'Invalid runtime identity or probe: ' + service)
        logs = k('-n', APPS, 'logs', pod['metadata']['name'], private=True)
        require(not any(x in logs for x in sensitive), 'Sensitive application logs')
        print(service, 'ready, probes active, runtime identity and logs checked')


def command(service, action, *args, expected='Complete', deadline=None, verified=None):
    require(headroom() >= 8, 'Pause before Job: low memory')
    template = json.loads(get('cm/' + service + '-command')['data']['job.json'])
    spec = template['spec']
    pod = spec['template']['spec']
    require(spec['backoffLimit'] == 0 and 0 < spec['activeDeadlineSeconds'] <= 300
            and pod['restartPolicy'] == 'Never' and pod['serviceAccountName'] == service + '-app',
            'Invalid Job policy')
    if verified:
        require(pod['containers'][0]['image'] == verified.ref(service), 'Command image mismatch')
    if deadline:
        spec['activeDeadlineSeconds'] = deadline
    pod['containers'][0]['args'] = [f'--{service}.action={action}', *args]
    ref = k('-n', APPS, 'create', '-f', '-', '-o', 'name', data=json.dumps(template))
    print(ref, action, *[x for x in args if '.key=' in x], flush=True)
    def done():
        conditions = get(ref).get('status', {}).get('conditions', [])
        return next((c for c in conditions if c['type'] in ('Complete', 'Failed')
                     and c['status'] == 'True'), None)
    wait_for(done, ref + ' timeout', spec['activeDeadlineSeconds'] + 45)
    condition = done()
    if deadline:
        require(condition.get('reason') == 'DeadlineExceeded', 'Deadline failure expected')
        print('DeadlineExceeded')
        return ''
    pod = get('pods', APPS, '-l', 'job-name=' + ref.split('/')[1])['items'][0]
    if verified:
        verified.observe(service, pod)
    exit_code = pod['status']['containerStatuses'][0]['state']['terminated']['exitCode']
    logs = k('-n', APPS, 'logs', ref, private=True)
    print(ref, 'exit', exit_code, condition.get('reason', condition['type']))
    require(condition['type'] == expected and (exit_code == 0) == (expected == 'Complete'),
            ref + ' unexpected exit, inspect this Job and pod events')
    return logs


def lifecycle():
    for service in SERVICES:
        deploy(service)
    before = snapshot()
    deploy('payment', secrets.token_hex(4))
    k('-n', APPS, 'rollout', 'status', 'deployment/payment', '--timeout=120s')
    after = snapshot()
    print('Single upgrade', before, after)
    require([s for s in before if before[s] != after[s]] == ['payment'], 'Release isolation')
    # Force a readiness-only failure on a single channel replica. Leave startup/liveness intact.
    path = '/spec/template/spec/containers/0/readinessProbe/tcpSocket/port'
    def patch(ops):
        k('-n', APPS, 'patch', 'deploy/channel', '--type=json', '-p', json.dumps(ops))
    def endpoints():
        return any(subnet.get('addresses') for subnet in get('endpoints/channel').get('subsets', []))
    require(endpoints(), 'No baseline channel endpoint')
    original = get('deploy/channel')['spec']['strategy']
    try:
        patch([dict(op='replace', path='/spec/strategy', value=dict(type='Recreate')),
               dict(op='replace', path=path, value=1)])
        def unready():
            pods = get('pods', APPS, '-l', 'app=channel,role=server')['items']
            return len(pods) == 1 and pods[0]['metadata']['uid'] != after['channel'][0] and any(
                c.get('started') and not c['ready'] and c['restartCount'] == 0
                for c in pods[0]['status'].get('containerStatuses', [])) and not endpoints()
        wait_for(unready, 'Readiness failure did not remove endpoint')
        time.sleep(8)
        require(unready() and identity(server('payment')) == after['payment'], 'Unexpected restart')
        print('Channel unready, endpoint removed, payment stable')
    finally:
        patch([dict(op='replace', path=path, value=9092),
               dict(op='replace', path='/spec/strategy', value=original)])
        k('-n', APPS, 'rollout', 'status', 'deployment/channel', '--timeout=120s')
    wait_for(endpoints, 'Channel endpoint not restored')
    require(identity(server('payment')) == after['payment'] and
            identity(server('inventory')) == after['inventory'], 'Cascade restart')
    args = ('--trade.buyer=7', '--trade.key=probe-only')
    require('NOT_FOUND' in command('trade', 'recover', *args), 'Unexpected probe key')
    require('Unknown local trade command' in command('trade', 'invalid', *args, expected='Failed'),
            'Missing diagnostic')
    command('trade', 'recover', *args, deadline=1)
    audit()


if __name__ == '__main__':
    owned()
    {'install': install, 'check': lifecycle, 'audit': audit}[sys.argv[1]]()
