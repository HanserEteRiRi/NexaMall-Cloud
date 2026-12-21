"""Apply both ends of each TCP route, then check live Services from labelled clients."""
import json
from contextlib import ExitStack

from identity import LOCKED, obj
from lab import APPS, INFRA, SERVICES, get, k, owned, require, wait_for

# Source and destination identities are (namespace, app, optional role).
INVENTORY = (APPS, 'inventory', 'server')
PAYMENT = (APPS, 'payment', 'server')
CHANNEL = (APPS, 'channel', 'server')
POSTGRES = (INFRA, 'postgres', '')
KAFKA = (INFRA, 'kafka', '')
TRADE_API = (APPS, 'trade', 'api')
TRADE_WORKER = (APPS, 'trade', 'worker')
PAYMENT_WORKER = (APPS, 'payment', 'worker')
CLIENT = (APPS, 'client', 'test')
RESIDENTS = (TRADE_API, TRADE_WORKER, PAYMENT_WORKER)
OBSERVE = 'observe'
PROMETHEUS = (OBSERVE, 'prometheus', '')
SCRAPE_TARGETS = (INVENTORY, PAYMENT, CHANNEL, *RESIDENTS)
METRICS_PORT = 9464
DB_PROBES = tuple((APPS, f'{app}-{role}', '') for _, app, role in RESIDENTS)
PORT = {INVENTORY: 9090, PAYMENT: 9091, CHANNEL: 9092, POSTGRES: 5432, KAFKA: 9092, TRADE_API: 9080}
ROUTES = {
    TRADE_API: (POSTGRES, INVENTORY, PAYMENT),
    TRADE_WORKER: (POSTGRES, INVENTORY, PAYMENT, KAFKA),
    PAYMENT_WORKER: (POSTGRES, KAFKA),
    CLIENT: (TRADE_API,),
    **{src: (POSTGRES,) for src in DB_PROBES},
    (APPS, 'trade', 'command'): (POSTGRES, INVENTORY, PAYMENT, KAFKA),
    (APPS, 'payment', 'command'): (POSTGRES, KAFKA),
    (APPS, 'channel', 'command'): (POSTGRES, PAYMENT),
    INVENTORY: (POSTGRES,),
    PAYMENT: (POSTGRES, CHANNEL),
    CHANNEL: (POSTGRES,),
    (INFRA, 'db-init', ''): (POSTGRES,),
    (INFRA, 'topics', ''): (KAFKA,),
    KAFKA: (KAFKA,),  # Controller 9093 stays on loopback.
    **{(APPS, service + '-' + suffix, ''): (POSTGRES,)
       for service in SERVICES for suffix in ('migrate', 'app')},
    (APPS, 'verify', ''): (),
    (INFRA, 'verify', ''): (),
}


def labels(source):
    _, app, role = source
    return dict(app=app, role=role) if role else dict(app=app)


def peer(ns, match):
    return dict(namespaceSelector=dict(matchLabels={'kubernetes.io/metadata.name': ns}),
                podSelector=dict(matchLabels=match))


def policy(name, ns, **spec):
    return obj('NetworkPolicy', name, ns, 'networking.k8s.io/v1', spec=spec)


def observe_policies():
    # Direct Pod IPs only. No DNS or service port access is needed for scraping.
    yield policy('default-deny', OBSERVE, podSelector={}, policyTypes=['Ingress', 'Egress'])
    yield policy('out-prometheus', OBSERVE, podSelector=dict(matchLabels=labels(PROMETHEUS)),
                 policyTypes=['Egress'],
                 egress=[dict(to=[peer(dst[0], labels(dst)) for dst in SCRAPE_TARGETS],
                              ports=[dict(protocol='TCP', port=METRICS_PORT)])])


def policies():
    for ns in (APPS, INFRA):
        yield policy('default-deny', ns, podSelector={}, policyTypes=['Ingress', 'Egress'])
    dns = dict(to=[peer('kube-system', {'k8s-app': 'kube-dns'})],
               ports=[dict(protocol=p, port=53) for p in ('UDP', 'TCP')])
    for src, targets in ROUTES.items():
        outbound = [dict(to=[peer(dst[0], labels(dst))],
                         ports=[dict(protocol='TCP', port=PORT[dst])]) for dst in targets]
        suffix = '-db-check' if src in DB_PROBES else ''
        yield policy('out-' + '-'.join(labels(src).values()) + suffix, src[0],
                     podSelector=dict(matchLabels=labels(src)), policyTypes=['Egress'],
                     egress=[dns, *outbound])
    for dst, port in PORT.items():
        sources = [peer(src[0], labels(src)) for src, targets in ROUTES.items() if dst in targets]
        yield policy('in-' + dst[1], dst[0], podSelector=dict(matchLabels=labels(dst)),
                     policyTypes=['Ingress'],
                     ingress=[{'from': sources, 'ports': [dict(protocol='TCP', port=port)]}])
    for dst in SCRAPE_TARGETS:
        yield policy(f'in-metrics-{dst[1]}-{dst[2]}', dst[0], podSelector=dict(matchLabels=labels(dst)),
                     policyTypes=['Ingress'],
                     ingress=[{'from': [peer(OBSERVE, labels(PROMETHEUS))],
                               'ports': [dict(protocol='TCP', port=METRICS_PORT)]}])


CHECK = r"""
sleep 3
while [ "$#" -gt 0 ]; do
    host=$1 port=$2 expected=$3
    shift 3
    nslookup "$host" >/dev/null || { echo "DNS failed $host"; exit 1; }
    if msg=$(nc -v -z -w 3 "$host" "$port" 2>&1); then
        actual=connected
    elif echo "$msg" | grep -qi 'timed out'; then
        actual=timeout
    else
        echo "$host:$port unexpected error: $msg"
        exit 1
    fi
    echo "$host:$port DNS=ok expected=$expected observed=$actual"
    test "$expected" = "$actual"
done
"""


def hostname(dst):
    service = 'trade-api' if dst == TRADE_API else dst[1]
    return f'{service}.{dst[0]}.svc.cluster.local'


def probe(src, denied):
    args = []
    for targets, expected in [(ROUTES[src], 'connected'), (denied, 'timeout')]:
        for dst in targets:
            args.extend([hostname(dst), str(PORT[dst]), expected])
    # No pod-template-hash: the server ReplicaSets cannot adopt these clients.
    # A readiness gate also keeps them out of the ready Service addresses.
    container = dict(name='check', image='busybox:1.37.0', imagePullPolicy='IfNotPresent',
                     securityContext=LOCKED, command=['sh', '-ec', CHECK, 'check', *args],
                     resources=dict(requests=dict(cpu='5m', memory='4Mi'),
                                    limits=dict(memory='32Mi')))
    return dict(apiVersion='v1', kind='Pod',
                metadata=dict(namespace=src[0], generateName='netcheck-', labels=labels(src)),
                spec=dict(serviceAccountName='verify', automountServiceAccountToken=False,
                          restartPolicy='Never', activeDeadlineSeconds=90,
                          readinessGates=[dict(conditionType='nexamall.local/never-ready')],
                          securityContext=dict(runAsUser=10001, runAsGroup=10001),
                          containers=[container]))


def check_routes(denied):
    with ExitStack() as cleanup:
        clients = {}
        for src, forbidden in denied.items():
            ref = k('-n', src[0], 'create', '-f', '-', '-o', 'name',
                    data=json.dumps(probe(src, forbidden)))
            cleanup.callback(k, '-n', src[0], 'delete', ref, '--ignore-not-found', '--wait=false')
            clients[src] = ref
        for src, ref in clients.items():
            def finished():
                return get(ref, src[0])['status']['phase'] in ('Succeeded', 'Failed')
            wait_for(finished, ref + ' timeout', 110)
            for line in k('-n', src[0], 'logs', ref).splitlines():
                print('/'.join(filter(None, src)), '->', line, flush=True)
            require(get(ref, src[0])['status']['phase'] == 'Succeeded', ref + ' failed')


def verify():
    # Explicit-only releases have no trade-api Service to resolve.
    targets = tuple(dst for dst in PORT if dst != TRADE_API)
    denied = {
        (APPS, 'verify', ''): targets,
        (INFRA, 'verify', ''): targets,
        (APPS, 'trade', 'command'): (CHANNEL,),
        (APPS, 'payment', 'command'): (CHANNEL, INVENTORY),
        (APPS, 'channel', 'command'): (INVENTORY, KAFKA),
        CHANNEL: (PAYMENT,),
        PAYMENT: (INVENTORY,),
        INVENTORY: (KAFKA,),
    }
    check_routes({src: denied.get(src, ()) for src in ROUTES
                  if src not in (*RESIDENTS, CLIENT, KAFKA)})
    # Do not create a lookalike Pod under the StatefulSet's selector.
    address = hostname(KAFKA)
    k('-n', INFRA, 'exec', 'kafka-0', '--', 'bash', '-ec',
      f'exec 3<>/dev/tcp/{address}/9092', timeout=15)
    print(f'infra/kafka -> {address}:9092 DNS=ok expected=connected observed=connected')


if __name__ == '__main__':
    owned()
    verify()
