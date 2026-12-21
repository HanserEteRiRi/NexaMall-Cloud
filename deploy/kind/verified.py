"""One in-memory approval and independent trust root per release experiment."""
from pathlib import Path
import tempfile
import json
import re

import delivery_gate
import lab
import migrate
import oci
import releases
from lab import APPS, SERVICES, get, require, run


def expect_rejection(call, reason):
    try:
        call()
    except RuntimeError as exc:
        if reason in str(exc):
            return reason
        raise
    raise RuntimeError('Negative gate incorrectly accepted')


def nodes():
    return [n for n in lab.owned() if lab.single_node() or not n.endswith('-control-plane')]


def inspect(node, ref, config):
    info = json.loads(run('docker', 'exec', node, 'crictl', 'inspecti', '-o', 'json', ref))['status']
    require(info['id'] == config and ref in info['repoDigests'], 'Node image mismatch')
    return dict(node=node, ref=ref, config=config)


def registered(node, ref, config):
    # The CRI plugin consumes containerd image events asynchronously.
    def visible():
        rows = json.loads(run('docker', 'exec', node, 'crictl', 'images', '-o', 'json'))['images']
        for row in rows:
            if ref in (row.get('repoDigests') or []):
                require(row['id'] == config, 'Unexpected CRI config')
                return True
        return False

    lab.wait_for(visible, 'Digest not visible in CRI: ' + ref, 45)
    return inspect(node, ref, config)


def preload(bundles):
    """The registry stays on loopback. Import verified OCI layouts without exposing a network port."""
    targets = nodes()
    for bundle in bundles:
        for service in SERVICES:
            lab.preflight()
            ref = bundle.ref(service, cached=False)
            item = bundle.report['origins'][service]
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp) / 'oci.tar'
                require(bundle.registry.archive(path, service, bundle.revision, item) == ref, 'Archive mismatch')
                for node in targets:
                    ctr = ['docker', 'exec', '-i', node, 'ctr', '-n', 'k8s.io', 'images']
                    local = ['--local'] if '--local' in run(*ctr, 'import', '--help') else []
                    with path.open('rb') as stream:
                        lab.guarded([*ctr, 'import', *local, '--snapshotter=overlayfs', '-'], stdin=stream)
                    rows = [row.split() for row in run(*ctr, 'list').splitlines() if row.startswith(ref + ' ')]
                    require(len(rows) == 1 and rows[0][2] == item['manifest'], 'Containerd descriptor mismatch')
                    record = registered(node, ref, bundle.config(service))
                    bundle.evidence['nodes'].append(record)
                    print('Verified CRI', record, flush=True)


class Bundle:
    def __init__(self, registry, signer, report, output):
        self.registry, self.signer, self.report = registry, signer, report
        self.revision = report['revision']
        require(self.revision in (oci.BASE, migrate.REV) and migrate.REV != oci.BASE, 'Unknown version')
        delivery_gate.verify(report, self.revision, output)
        self.approved = oci.digest(oci.encode(report))
        require(oci.digest((output / 'approved.json').read_bytes()) == self.approved, 'Approval mismatch')
        self.evidence = dict(revision=self.revision, approved=self.approved, signatures={}, negative={},
                             nodes=[], pods=[], deployments=[])
        for service in SERVICES:
            ref = self.source(service)
            args = ref, service, self.revision, self.approved
            unsigned = signer.unsigned(*args)
            self.evidence['signatures'][service] = signer.sign(*args)
            if service == 'payment':
                self.evidence['negative'].update(signer.negatives(*args), unsigned=unsigned)
                changed = dict(report['origins'][service], manifest='sha256:' + '0' * 64)
                self.evidence['negative']['digest'] = expect_rejection(
                    lambda: registry.check(service, self.revision, changed), 'unapproved digest')

    def moved(self, deploy):
        service = 'payment'
        _, doc = self.registry.request(service, self.revision)
        other = dict(doc, annotations={'lab': 'retargeted'})
        try:
            self.registry.request(service, self.revision, oci.encode(other))
            self.evidence['negative']['moved'] = expect_rejection(deploy, 'Tag moved')
        finally:
            self.registry.request(service, self.revision, oci.encode(doc))
        self.ref(service)

    def config(self, service):
        return self.report['images'][service]['id']

    def source(self, service):
        require(self.approved == oci.digest(oci.encode(self.report)), 'Approval changed')
        item = self.report['origins'][service]
        require(item['config'] == self.config(service), 'Untested config')
        return self.registry.check(service, self.revision, item)

    def ref(self, service, cached=True):
        ref = self.source(service)
        self.signer.verify(ref, service, self.revision, self.approved)
        if cached:
            targets = nodes()
            if not lab.single_node() and service != 'inventory':
                require(lab.NAME + '-worker' in targets, 'Missing fixed deployment target')
                targets = [lab.NAME + '-worker']
            for node in targets:
                inspect(node, ref, self.config(service))
        return ref

    def observe(self, service, pod):
        ref = self.source(service)
        spec = pod['spec']
        container, = spec['containers']
        status, = pod['status']['containerStatuses']
        require(container['image'] == ref and container['imagePullPolicy'] == 'Never' and
                status['imageID'].removeprefix('docker-pullable://') in
                (ref, self.config(service), ref.split('@')[1]), 'Unexpected running image')
        record = inspect(spec['nodeName'], ref, self.config(service))
        self.evidence['pods'].append(dict(record, uid=pod['metadata']['uid'], name=pod['metadata']['name'],
                                          imageID=status['imageID']))

    def audit(self, service, hook=None):
        pods = get('pods', APPS, '-l', f'app in ({service},{service}-migrate)')['items']
        roles = set()
        for pod in pods:
            role = pod['metadata']['labels'].get('role')
            if role not in ('migrate', 'api', 'worker', 'server') or pod['metadata'].get('deletionTimestamp'):
                continue
            if role == 'migrate':
                require(pod['status']['phase'] == 'Succeeded', 'Migration incomplete')
            else:
                require(pod['status']['containerStatuses'][0]['ready'], 'Workload unavailable')
            (hook if hook and role == 'migrate' else self).observe(service, pod)
            roles.add(role)
        expected = {'api', 'worker'} if service == 'trade' else {'server'}
        if service == 'payment':
            expected.add('worker')
        require(roles == expected | {'migrate'}, 'Missing delivery role')

    def command(self, service, action, *args):
        return releases.command(service, action, *args, verified=self)

    def deploy(self, service, *, pause='', unready=False):
        require(lab.headroom() >= 8, 'Pause before delivery: low memory')
        ref = self.ref(service)
        options = ['--set-string', 'revision=' + self.revision, '--set-string', 'deliveryRef=' + ref]
        settings = dict(inventory='server.replicas=2', trade='api.replicas=1,worker.replicas=2',
                        payment='worker.replicas=1,worker.leaseSeconds=45', channel='')
        if not lab.single_node():
            options.extend(['--set-string', 'deliveryNode=' + lab.NAME + '-worker'])
        if service == 'trade' and self.revision == migrate.REV:
            options.extend(['--set', 'worker.pause=armed-delivery'])
        if settings[service]:
            options.extend(['--set', settings[service]])
        if pause:
            require(service == 'payment' and pause == 'ack', 'Unsupported pause')
            options.extend(['--set-string', 'worker.pause=ack'])
        if unready:
            require(service == 'payment' and self.revision == migrate.REV, 'Only candidate payment')
            options.extend(['--set', 'deliveryUnready=true'])
        rendered = releases.helm('template', service, releases.CHART, *options)
        images = re.findall(r'^\s*"?image"?:\s*"?([^",\s]+)', rendered, re.M)
        require(len(images) == dict(channel=3, inventory=2, trade=4, payment=4)[service]
                and set(images) == {ref} and 'kind: Secret' not in rendered, 'Unsafe Helm images')
        self.evidence['deployments'].append(dict(service=service, ref=ref, pause=pause, unready=unready))
        print('Deploying', service, ref, flush=True)
        releases.helm('upgrade', '--install', service, releases.CHART, '--atomic', '--wait',
                      '--timeout', '55s' if unready else '3m', *options)
        require(not unready, 'Unready rollout succeeded')
        for deploy in get('deployments', APPS)['items']:
            if deploy['spec']['template']['metadata']['labels'].get('app') == service:
                lab.k('-n', APPS, 'rollout', 'status', 'deployment/' + deploy['metadata']['name'],
                      '--timeout=180s')
        self.audit(service)
