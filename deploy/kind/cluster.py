"""Create, check or remove one isolated Docker Desktop lab."""
import base64
import hashlib
import json
import os
import secrets
import sys

from lab import preflight, single_node, fingerprint, local_docker, NAME, CONFIG, HOME, apply, get, k, load_images, nodes, owned, require, run

NODE = 'kindest/node:v1.32.2@sha256:f226345927d7e348497136874b6d207e0b32cc52154ad8323129352923a3142f'
CNI = 'https://raw.githubusercontent.com/projectcalico/calico/v3.29.3/manifests/calico.yaml'
SHA = '9a575859428b822a224dedafc4238555b6b0f910f2abf12983f20f871860914e'
BOX = 'busybox:1.37.0'
IMAGES = [BOX] + ['calico/' + x + ':v3.29.3' for x in ('cni', 'node', 'kube-controllers')]
CP = NAME + '-control-plane'


def create():
    preflight(cold=True)
    local_docker()
    expected = {CP, NAME + '-worker', NAME + '-worker2', NAME + '-worker3'}
    require(expected.isdisjoint(run('docker', 'ps', '-a', '--format', '{{.Names}}').splitlines()),
            'Container name conflict')
    require(run('docker', 'info', '--format', '{{.OSType}}') == 'linux', 'Linux Docker required')
    require(not HOME.exists() and not nodes() and NAME not in
            run('docker', 'network', 'ls', '--format', '{{.Name}}').splitlines(), 'Name conflict')
    HOME.mkdir(mode=0o700)
    if os.name == 'nt':
        run('icacls', str(HOME), '/inheritance:r', '/grant:r', run('whoami') + ':(OI)(CI)F')
    manifest = run('curl.exe' if os.name == 'nt' else 'curl', '-fsSL', '--retry', '3', CNI, binary=True)
    require(hashlib.sha256(manifest).hexdigest() == SHA, 'Unexpected Calico manifest')
    (HOME / 'calico.yaml').write_bytes(manifest)
    for image in IMAGES:
        if not run('docker', 'images', '-q', image):
            run('docker', 'pull', image, timeout=600)
    enc = HOME / 'encryption.json'
    key = base64.b64encode(secrets.token_bytes(32)).decode()
    enc.write_text(json.dumps(dict(apiVersion='apiserver.config.k8s.io/v1',
        kind='EncryptionConfiguration', resources=[dict(resources=['secrets'], providers=[
            dict(aescbc=dict(keys=[dict(name='lab', secret=key)])), dict(identity={})])])))
    patch = """kind: ClusterConfiguration
apiServer:
  extraArgs:
    encryption-provider-config: /etc/kubernetes/lab/encryption.json
  extraVolumes:
  - name: lab
    hostPath: /etc/kubernetes/lab
    mountPath: /etc/kubernetes/lab
    readOnly: true
    pathType: Directory
"""
    control = dict(role='control-plane', kubeadmConfigPatches=[patch],
                   extraMounts=[dict(hostPath=str(enc), readOnly=True,
                                     containerPath='/etc/kubernetes/lab/encryption.json')])
    config = dict(kind='Cluster', apiVersion='kind.x-k8s.io/v1alpha4',
                  networking=dict(disableDefaultCNI=True, podSubnet='10.244.0.0/16'),
                  nodes=[control] + [dict(role='worker')] * (0 if single_node() else 3))
    print('Creating', NAME)
    run('kind', 'create', 'cluster', '--name', NAME, '--kubeconfig', CONFIG, '--image', NODE,
        '--config', '-', data=json.dumps(config), timeout=600)
    record()
    install_cni()


def record():
    ids = nodes()
    require(len(ids) == (1 if single_node() else 4), 'Incomplete node set')
    network = run('docker', 'network', 'inspect', NAME, '--format', '{{.Id}}')
    volumes = run('docker', 'inspect', '--format',
                  '{{range .Mounts}}{{if eq .Type "volume"}}{{.Name}}{{end}}{{end}}', *ids).split()
    (HOME / 'resources.json').write_text(json.dumps(dict(network=network, volumes=volumes)))
    (HOME / 'config.sha256').write_text(fingerprint())
    (HOME / 'nodes.json').write_text(json.dumps(ids))


def install_cni():
    load_images(*IMAGES, control=True)
    manifest = (HOME / 'calico.yaml').read_bytes()
    require(hashlib.sha256(manifest).hexdigest() == SHA, 'Unexpected Calico manifest')
    k('apply', '-f', '-', data=manifest)
    k('rollout', 'status', 'daemonset/calico-node', '-n', 'kube-system', '--timeout=240s')
    k('wait', 'node', '--all', '--for=condition=Ready', '--timeout=180s')
    k('rollout', 'status', 'deploy/coredns', '-n', 'kube-system', '--timeout=120s')


def encryption(ns):
    sample = secrets.token_hex(32)
    apply(dict(apiVersion='v1', kind='Secret', metadata=dict(name='sample', namespace=ns),
               stringData=dict(value=sample)), private=True)
    path = '/etc/kubernetes/pki/etcd/'
    raw = k('-n', 'kube-system', 'exec', 'etcd-' + CP, '--', 'etcdctl',
            '--cacert=' + path + 'ca.crt', '--cert=' + path + 'server.crt',
            '--key=' + path + 'server.key', 'get', '/registry/secrets/' + ns + '/sample',
            '--print-value-only', private=True, binary=True)
    encoded = get('secret/sample', ns)['data']['value']
    require(base64.b64decode(encoded).decode() == sample and raw.startswith(b'k8s:enc:aescbc:v1:lab:')
            and sample.encode() not in raw and encoded.encode() not in raw, 'Encryption check failed')
    print('Secret readback and etcd ciphertext verified')


def check():
    ids = owned()
    labels = [node['metadata']['labels'] for node in get('nodes')['items']]
    require(len(labels) == (1 if single_node() else 4) and sum('node-role.kubernetes.io/control-plane' in x for x in labels) == 1,
            'Unexpected node topology')
    print(k('wait', 'node', '--all', '--for=condition=Ready', '--timeout=120s'))
    ns = 'check-' + secrets.token_hex(4)
    k('create', 'ns', ns)
    try:
        encryption(ns)
        for name, cmd in [('server', 'httpd -f -p 8080'), ('client', 'sleep 300')]:
            k('-n', ns, 'run', name, '--image=' + BOX, '--restart=Never',
              '--labels=role=' + name, '--command', '--', *cmd.split())
        k('-n', ns, 'wait', 'pods', '--all', '--for=condition=Ready', '--timeout=90s')
        k('-n', ns, 'exec', 'server', '--', 'sh', '-ec', 'echo ready > index.html')
        ip = get('pod/server', ns)['status']['podIP']
        def client(cmd):
            return k('-n', ns, 'exec', 'client', '--', 'sh', '-ec', cmd)
        client('nslookup kubernetes.default.svc.cluster.local')
        policy = dict(apiVersion='networking.k8s.io/v1', kind='NetworkPolicy',
                      metadata=dict(namespace=ns, name='deny'),
                      spec=dict(podSelector={}, policyTypes=['Ingress']))
        connect = f'test "$(wget -T 3 -t 1 -qO- http://{ip}:8080/)" = ready'
        client(connect)
        apply(policy)
        client(f'sleep 5; wget -T 3 -t 1 -O- http://{ip}:8080/ 2>&1 | grep -i "timed out"')
        policy['metadata']['name'] = 'allow'
        policy['spec'].update(podSelector=dict(matchLabels=dict(role='server')),
            ingress=[{'from': [dict(podSelector=dict(matchLabels=dict(role='client')))],
                      'ports': [dict(port=8080)]}])
        apply(policy)
        client('sleep 4; ' + connect)
        print('DNS OK, TCP 8080 allowed / denied / allowed')
        print(run('docker', 'stats', '--no-stream', '--format', '{{.Name}} {{.MemUsage}} {{.CPUPerc}}', *ids))
    finally:
        k('delete', 'ns', ns, '--timeout=120s')


def delete():
    owned()
    state = json.loads((HOME / 'resources.json').read_text())
    network = state['network']
    require(network == run('docker', 'network', 'inspect', NAME, '--format', '{{.Id}}'),
            'Network ownership mismatch')
    run('kind', 'delete', 'cluster', '--name', NAME, '--kubeconfig', CONFIG)
    require(not nodes(), 'Nodes still present')
    if network in run('docker', 'network', 'ls', '--no-trunc', '-q').split():
        run('docker', 'network', 'rm', network)
    require(set(state['volumes']).isdisjoint(run('docker', 'volume', 'ls', '-q').split()),
            'Check residual node volumes')
    for filename in ['resources.json', 'nodes.json', 'config.sha256', 'encryption.json', 'config', 'calico.yaml']:
        (HOME / filename).unlink(missing_ok=True)
    HOME.rmdir()
    print('Removed', NAME)


if __name__ == '__main__':
    {'create': create, 'cni': install_cni, 'check': check, 'delete': delete}[sys.argv[1]]()
