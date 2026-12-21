"""Direct, tokenless probes of the six internal management listeners."""
from contextlib import contextmanager
from ipaddress import ip_address
import json
import re

from identity import LOCKED, account
from lab import APPS, apply, get, k, owned, require
from network import METRICS_PORT, OBSERVE, PROMETHEUS, SCRAPE_TARGETS, observe_policies


def setup():
    apply(dict(apiVersion='v1', kind='Namespace', metadata=dict(name=OBSERVE)))
    apply(*observe_policies())
    apply(account('default', OBSERVE), account('metrics-check', OBSERVE))


@contextmanager
def _client(app):
    container = dict(name='check', image='busybox:1.37.0', imagePullPolicy='IfNotPresent',
                     command=['sleep', '1800'], securityContext=LOCKED,
                     resources=dict(requests=dict(cpu='5m', memory='4Mi'), limits=dict(memory='32Mi')))
    pod = dict(apiVersion='v1', kind='Pod',
               metadata=dict(namespace=OBSERVE, generateName='scrape-', labels=dict(app=app)),
               spec=dict(serviceAccountName='metrics-check', automountServiceAccountToken=False,
                         enableServiceLinks=False, restartPolicy='Never', terminationGracePeriodSeconds=1,
                         securityContext=dict(runAsUser=10001, runAsGroup=10001), containers=[container]))
    ref = k('-n', OBSERVE, 'create', '-f', '-', '-o', 'name', data=json.dumps(pod))
    try:
        k('-n', OBSERVE, 'wait', ref, '--for=condition=Ready', '--timeout=90s')

        def execute(*args):
            return k('-n', OBSERVE, 'exec', ref, '--', *args, timeout=30, private=True)
        yield execute
    finally:
        k('-n', OBSERVE, 'delete', ref, '--ignore-not-found', '--timeout=30s')


def _url(ip):
    address = ip_address(ip)
    host = str(address) if address.version == 4 else f'[{address}]'
    return f'http://{host}:{METRICS_PORT}/actuator'


def _read(execute, ip, path):
    return execute('wget', '-q', '-T', '10', '-O', '-', _url(ip) + path)


@contextmanager
def scraper():
    setup()
    with _client(PROMETHEUS[1]) as execute:
        yield lambda ip: _read(execute, ip, '/prometheus')


def validate(text, service, role):
    samples = [line for line in text.splitlines() if line and not line.startswith('#')]
    for prefix in ('jvm_memory_', 'jvm_threads_', 'process_', 'hikaricp_'):
        family = [line for line in samples if line.startswith(prefix)]
        require(family, f'{service}/{role} missing {prefix}')
        for line in family:
            tags = dict(re.findall(r'[{,]([a-zA-Z_][a-zA-Z0-9_]*)="([^"]*)"', line))
            require(tags.get('service') == service and tags.get('role') == role,
                    f'{service}/{role} incorrect {prefix} labels')
    return len(samples)


# Discard bodies even on an unexpected 200. A network error cannot pass as a 404.
REDACTED = r"""
for path in env configprops heapdump; do
    result=$(wget -S -T 5 -O /dev/null "$1/$path" 2>&1) && exit 1
    echo "$result" | grep -Eq 'HTTP/[0-9.]+ 404([[:space:]]|$)' || exit 1
done
"""
DENIED = r"""
result=$(nc -v -z -w 3 "$1" "$2" 2>&1) && exit 1
echo "$result" | grep -qi 'timed out'
"""


def verify():
    setup()
    with _client(PROMETHEUS[1]) as authorized, _client('unauthorized') as denied:
        for _, service, role in SCRAPE_TARGETS:
            selector = f'app={service},role={role}'
            pods = get('pods', APPS, '-l', selector)['items']
            active = [p for p in pods if not p['metadata'].get('deletionTimestamp')]
            require(active, 'Missing metrics target ' + selector)
            for pod in active:
                name = pod['metadata']['name']
                require(any(c['type'] == 'Ready' and c['status'] == 'True'
                            for c in pod['status'].get('conditions', [])), name + ' not ready')
                ip = pod['status']['podIP']
                print('Checking metrics', name, flush=True)
                health = json.loads(_read(authorized, ip, '/health'))
                require(health == {'status': 'UP'}, name + ' health failed or exposed details')
                count = validate(_read(authorized, ip, '/prometheus'), service, role)
                authorized('sh', '-ec', REDACTED, 'check', _url(ip))
                denied('sh', '-ec', DENIED, 'check', ip, str(METRICS_PORT))
                print(f'{name} health=UP service={service} role={role} samples={count} '
                      'env/configprops/heapdump=404 unauthorized=timeout', flush=True)


if __name__ == '__main__':
    owned()
    verify()
