"""Pinned KEDA installation for the disposable single-node Actions lab."""
import hashlib
from ipaddress import IPv4Address
import json
from pathlib import Path
import re
import tempfile

import lab
from network import peer, policy

NS = 'keda'
VERSION = '2.17.2'
SOURCE = f'https://kedacore.github.io/charts/keda-{VERSION}.tgz'
SHA = '668abc60b4e7cfa28134f8be727a376d8ab90a5dc9fda72ecf5fc7e86a8dffa0'
IMAGES = tuple(f'ghcr.io/kedacore/{name}:{VERSION}' for name in ('keda', 'keda-metrics-apiserver'))
OPERATOR = {'app.kubernetes.io/name': 'keda-operator'}
ADAPTER = {'app.kubernetes.io/name': 'keda-operator-metrics-apiserver'}
API = 'apiservice/v1beta1.external.metrics.k8s.io'
VALUES = dict(
    watchNamespace=lab.APPS, image=dict(pullPolicy='Never'),
    webhooks=dict(enabled=False), rbac=dict(enabledCustomScaledRefKinds=False),
    permissions={role: dict(restrict=dict(secret=True)) for role in ('operator', 'metricServer')},
    resources={role: dict(requests=dict(cpu='50m', memory='64Mi'), limits=dict(cpu='500m', memory='256Mi'))
               for role in ('operator', 'metricServer')})


def policies(node_ip, api_ip):
    node = dict(ipBlock=dict(cidr=f'{IPv4Address(node_ip)}/32'))
    api = dict(ipBlock=dict(cidr=f'{IPv4Address(api_ip)}/32'))
    yield policy('default-deny', NS, podSelector={}, policyTypes=['Ingress', 'Egress'])
    dns = dict(to=[peer('kube-system', {'k8s-app': 'kube-dns'})],
               ports=[dict(protocol=p, port=53) for p in ('TCP', 'UDP')])
    common = [dns, dict(to=[api], ports=[dict(port=443)]), dict(to=[node], ports=[dict(port=6443)])]
    yield policy('operator', NS, podSelector=dict(matchLabels=OPERATOR), policyTypes=['Ingress', 'Egress'],
                 ingress=[{'from': [peer(NS, ADAPTER)], 'ports': [dict(port=9666)]}],
                 egress=[*common, dict(to=[peer(lab.INFRA, dict(app='kafka'))], ports=[dict(port=9092)])])
    yield policy('adapter', NS, podSelector=dict(matchLabels=ADAPTER), policyTypes=['Ingress', 'Egress'],
                 ingress=[{'from': [node], 'ports': [dict(port=6443)]}],
                 egress=[*common, dict(to=[peer(NS, OPERATOR)], ports=[dict(port=9666)])])


def check_chart(raw):
    lab.require(hashlib.sha256(raw).hexdigest() == SHA, 'Unexpected KEDA chart digest')


def check_rendered(rendered):
    images = re.findall(r'^ +image: "([^"]+)" *$', rendered, re.M)
    lab.require(sorted(images) == sorted(IMAGES) and rendered.count('imagePullPolicy: Never') == 2,
                'Unexpected KEDA images or pull policy')
    for variable, value in [('WATCH_NAMESPACE', lab.APPS), ('KEDA_RESTRICT_SECRET_ACCESS', 'true')]:
        matches = re.findall(r'- name: ' + variable + r'\s+value: "([^"]*)"', rendered)
        lab.require(matches == [value, value], 'Unexpected KEDA ' + variable)
    lab.require(not re.search(r'^kind: (?:Cluster)?CloudEventSource|^kind: ValidatingWebhookConfiguration',
                              rendered, re.M), 'Unexpected KEDA integration')


def preload():
    digests = {}
    for image in IMAGES:
        lab.preflight()
        lab.run('docker', 'pull', image, timeout=300)
        info = json.loads(lab.run('docker', 'image', 'inspect', image))[0]
        pattern = re.escape(image.split(':')[0]) + r'@sha256:[0-9a-f]{64}'
        digest = next((d for d in info.get('RepoDigests') or [] if re.fullmatch(pattern, d)), None)
        lab.require(digest, 'Missing official repository digest for ' + image)
        digests[image] = digest
    lab.load_images(*IMAGES)
    return digests


def install():
    lab.require(lab.single_node(), 'KEDA requires the single-node Actions lab')
    node, = lab.owned()
    lab.preflight()
    for resource in ('namespace/keda', API, 'crd/scaledobjects.keda.sh'):
        lab.require(not lab.k('get', resource, '--ignore-not-found', '-oname'), 'Existing ' + resource)
    lab.k('get', 'namespace/' + lab.APPS, '-oname')
    node_ip, = (x['address'] for x in lab.get('node/' + node, 'kube-system')['status']['addresses']
                if x['type'] == 'InternalIP')
    api_ip = lab.get('service/kubernetes', 'default')['spec']['clusterIP']
    raw = lab.run('curl', '-fsSL', '--retry', '3', SOURCE, binary=True)
    check_chart(raw)
    with tempfile.TemporaryDirectory() as tmp:
        chart = Path(tmp) / f'keda-{VERSION}.tgz'
        chart.write_bytes(raw)
        args = [NS, str(chart), '-n', NS, '-f', '-']
        values = json.dumps(VALUES)
        check_rendered(lab.run('helm', 'template', *args, data=values))
        images = preload()
        lab.preflight()
        lab.owned()
        lab.k('create', 'namespace', NS)
        lab.apply(*policies(node_ip, api_ip))
        lab.run('helm', '--kubeconfig', lab.CONFIG, '--kube-context', 'kind-' + lab.NAME,
                'install', *args, '--wait', '--timeout', '4m', data=values, timeout=280)
    lab.k('wait', API, '--for=condition=Available', '--timeout=90s')
    return dict(chart=SOURCE, version=VERSION, sha256=SHA, images=images, namespace=NS,
                watch_namespace=lab.APPS, resources=VALUES['resources'])
