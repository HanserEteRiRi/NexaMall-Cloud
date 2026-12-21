"""Resource metrics for the disposable single-node Actions lab only.

The kind kubelet uses a self-signed serving certificate. Only this isolated
experiment permits --kubelet-insecure-tls and the upstream aggregation TLS
exception. The API server and kubelet are reached by their internal IPs.
"""
import hashlib
from ipaddress import IPv4Address
import json
import re

import lab

VERSION = 'v0.7.2'
SOURCE = f'https://github.com/kubernetes-sigs/metrics-server/releases/download/{VERSION}/components.yaml'
SHA = 'f103539a54ed72efe66616afc74a8bfaed651703cb3918797599046af5617441'
REPO = 'registry.k8s.io/metrics-server/metrics-server'
IMAGE = REPO + ':' + VERSION
DIGEST = 'sha256:ffcb2bf004d6aa0a17d90e0247cf94f2865c8901dcab4427034c341951c239f9'
SYSTEM = 'kube-system'
API = 'v1beta1.metrics.k8s.io'


def manifest(raw):
    lab.require(hashlib.sha256(raw).hexdigest() == SHA, 'Unexpected metrics-server release manifest')
    # Do not extend admin/edit/view roles with cluster metrics access.
    docs = [doc for doc in raw.decode().split('\n---\n') if 'name: system:aggregated-metrics-reader' not in doc]
    text = '\n---\n'.join(docs)
    lab.require(len(docs) == 8 and text.count('image: ' + IMAGE + '\n') == 1, 'Unexpected release layout')
    for original, replacement in (
            ('imagePullPolicy: IfNotPresent', 'imagePullPolicy: Never'),
            ('--kubelet-preferred-address-types=InternalIP,ExternalIP,Hostname',
             '--kubelet-preferred-address-types=InternalIP\n        - --kubelet-insecure-tls'),
            ('        resources:\n', '        resources:\n          limits: {cpu: 500m, memory: 256Mi}\n'),
            ('emptyDir: {}', 'emptyDir: {sizeLimit: 16Mi}'),
            ('      priorityClassName: system-cluster-critical\n', '')):
        lab.require(text.count(original) == 1, 'Unexpected metrics-server settings')
        text = text.replace(original, replacement)
    return text


def policy(node_ip, api_ip):
    node = dict(ipBlock=dict(cidr=f'{IPv4Address(node_ip)}/32'))
    api = dict(ipBlock=dict(cidr=f'{IPv4Address(api_ip)}/32'))
    return dict(apiVersion='networking.k8s.io/v1', kind='NetworkPolicy',
                metadata=dict(namespace=SYSTEM, name='nm-resource-metrics'),
                spec=dict(podSelector=dict(matchLabels={'k8s-app': 'metrics-server'}),
                          policyTypes=['Ingress', 'Egress'],
                          ingress=[{'from': [node], 'ports': [dict(port=10250)]}],
                          egress=[dict(to=[node], ports=[dict(port=6443), dict(port=10250)]),
                                  dict(to=[api], ports=[dict(port=443)])]))


def millicores(quantity):
    match = re.fullmatch(r'(\d+(?:\.\d+)?)([num]?)', quantity)
    lab.require(match, 'Unsupported CPU quantity')
    return float(match[1]) * {'n': 1e-6, 'u': 1e-3, 'm': 1., '': 1000.}[match[2]]


def cpu():
    lab.require(lab.single_node(), 'Resource metrics require the single-node Actions lab')
    lab.owned()
    path = f'/apis/metrics.k8s.io/v1beta1/namespaces/{lab.APPS}/pods?labelSelector=app%3Dtrade%2Crole%3Dapi'
    try:
        items = json.loads(lab.k('get', '--raw', path, '--request-timeout=5s'))['items']
    except RuntimeError as error:
        if 'ServiceUnavailable' in str(error) or 'NotFound' in str(error):
            return {}
        raise
    samples = {}
    for item in items:
        meta = item['metadata']
        containers = item.get('containers', [])
        if meta['namespace'] == lab.APPS and meta['name'].startswith('trade-api-') and containers:
            samples[meta['name']] = sum(millicores(c['usage']['cpu']) for c in containers)
    return samples


def install():
    lab.require(lab.single_node(), 'Resource metrics require the single-node Actions lab')
    node, = lab.owned()
    lab.preflight()
    lab.require(not lab.k('get', 'apiservice/' + API, '--ignore-not-found', '-oname'),
                'Refusing to replace an existing resource metrics API')
    node_ip, = (x['address'] for x in lab.get('node/' + node, SYSTEM)['status']['addresses']
                if x['type'] == 'InternalIP')
    api_ip = lab.get('service/kubernetes', 'default')['spec']['clusterIP']
    components = manifest(lab.run('curl', '-fsSL', '--retry', '3', SOURCE, binary=True))
    if not lab.run('docker', 'images', '-q', IMAGE):
        lab.run('docker', 'pull', IMAGE)
    info = json.loads(lab.run('docker', 'image', 'inspect', IMAGE))[0]
    lab.require(REPO + '@' + DIGEST in (info.get('RepoDigests') or []), 'Unverified metrics-server image')
    lab.load_images(IMAGE)
    lab.preflight()
    lab.apply(policy(node_ip, api_ip))
    lab.k('apply', '--server-side', '-f', '-', data=components)
    lab.k('-n', SYSTEM, 'rollout', 'status', 'deployment/metrics-server', '--timeout=150s')
    lab.k('wait', 'apiservice/' + API, '--for=condition=Available', '--timeout=90s')
    lab.wait_for(cpu, 'No trade API CPU samples from metrics.k8s.io')
    return dict(version=VERSION, image=IMAGE, digest=DIGEST, image_id=info['Id'],
                source=SOURCE, manifest_sha256=SHA, resolution_seconds=15, kubelet_insecure_tls=True)
