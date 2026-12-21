"""Check resident identities and routes, and run test requests inside the lab."""
from contextlib import contextmanager
import json
from urllib.parse import urlencode

from identity import LOCKED
from lab import APPS, get, k, owned, require
from network import CLIENT, DB_PROBES, PORT, RESIDENTS, ROUTES, check_routes, labels


def audit_spec(name, spec):
    require(spec.get('serviceAccountName') == name and spec.get('automountServiceAccountToken') is False,
            name + ' must use its own identity without a token')
    require(len(spec['containers']) == 1 and not spec.get('initContainers')
            and not spec.get('imagePullSecrets') and not spec.get('hostNetwork')
            and all('emptyDir' in v for v in spec.get('volumes', [])),
            name + ' unexpected container, network or volume')
    container = spec['containers'][0]
    require(all(container['securityContext'].get(key) == value for key, value in LOCKED.items())
            and all(p in container for p in ('startupProbe', 'readinessProbe', 'livenessProbe')),
            name + ' missing security controls or probes')
    refs = {v['name']: v['valueFrom']['secretKeyRef'] for v in container.get('env', [])
            if 'secretKeyRef' in v.get('valueFrom', {})}
    require(refs == {'SPRING_DATASOURCE_' + key.upper(): dict(name=name, key=key)
                     for key in ('username', 'password')}
            and all('secretRef' not in source for source in container.get('envFrom', [])),
            name + ' unexpected credential references')


def verify():
    for src in RESIDENTS:
        _, app, role = src
        name = f'{app}-{role}'
        deployment = get('deployment/' + name)
        template = deployment['spec']['template']
        require(labels(src).items() <= template['metadata']['labels'].items(), name + ' label mismatch')
        require(get('sa/' + name).get('automountServiceAccountToken') is False, name + ' SA mounts token')
        audit_spec(name, template['spec'])
        pods = get('pods', APPS, '-l', f'app={app},role={role}')['items']
        active = [pod for pod in pods if not pod['metadata'].get('deletionTimestamp')]
        require(len(active) == deployment['spec']['replicas'] > 0, name + ' replica mismatch')
        for pod in active:
            audit_spec(name, pod['spec'])
            require(pod['status']['containerStatuses'][0]['ready'], name + ' not ready')
        print(name, 'ready replicas', len(active), 'dedicated SA and Secret, no token', flush=True)
    sources = (*RESIDENTS, CLIENT, *DB_PROBES, (APPS, 'verify', ''))
    check_routes({src: tuple(dst for dst in PORT if dst not in ROUTES[src]) for src in sources})


@contextmanager
def client(node=None):
    """Reuse one tokenless Pod. The readiness probe checks the actual API path."""
    url = 'http://trade-api:9080'
    container = dict(name='client', image='busybox:1.37.0', imagePullPolicy='IfNotPresent',
                     command=['sleep', '1800'], securityContext=LOCKED,
                     resources=dict(requests=dict(cpu='5m', memory='4Mi'), limits=dict(memory='32Mi')),
                     readinessProbe={'exec': dict(command=['wget', '-q', '-T', '3', '-O', '-', url + '/ready']),
                                     'periodSeconds': 3, 'timeoutSeconds': 4})
    pod = dict(apiVersion='v1', kind='Pod',
               metadata=dict(namespace=APPS, generateName='trade-client-', labels=labels(CLIENT)),
               spec=dict(serviceAccountName='verify', automountServiceAccountToken=False,
                         enableServiceLinks=False, restartPolicy='Never', terminationGracePeriodSeconds=1,
                         securityContext=dict(runAsUser=10001, runAsGroup=10001), containers=[container]))
    if node:
        pod['spec']['nodeSelector'] = {'kubernetes.io/hostname': node}
    ref = k('-n', APPS, 'create', '-f', '-', '-o', 'name', data=json.dumps(pod))
    try:
        k('-n', APPS, 'wait', ref, '--for=condition=Ready', '--timeout=90s')

        def post(path, body):
            require(path.startswith('/'), 'Expected an absolute API path')
            form = body if isinstance(body, str) else urlencode(body)
            return k('-n', APPS, 'exec', ref, '--', 'wget', '-q', '-T', '45', '-O', '-',
                     '--post-data', form, url + path, timeout=55)

        yield post
    finally:
        k('-n', APPS, 'delete', ref, '--ignore-not-found', '--timeout=30s')


if __name__ == '__main__':
    owned()
    verify()
