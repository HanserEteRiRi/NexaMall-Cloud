"""Only the loopback endpoint returned by our temporary Distribution container is writable."""
from contextlib import contextmanager
from hashlib import sha256
import http.client
import io
import tarfile
import json
import os
import re
import secrets
from time import sleep

import lab
from lab import SERVICES, require, run

OCI = 'application/vnd.oci.image.manifest.v1+json'
DOCKER = 'application/vnd.docker.distribution.manifest.v2+json'
ACCEPT = ', '.join((OCI, DOCKER, 'application/vnd.oci.image.index.v1+json',
                    'application/vnd.docker.distribution.manifest.list.v2+json'))
REGISTRY = 'registry:2.8.3'
BASE = 'a66f98c5ae9f3d6b73e8a6606b7eb24e4d11efb3'


def encode(doc):
    return json.dumps(doc, sort_keys=True, separators=(',', ':'), allow_nan=False).encode()


def digest(data):
    return 'sha256:' + sha256(data).hexdigest()


def layout(target, service, revision, permissions):
    require(service in SERVICES and re.fullmatch('[a-f0-9]{40}', revision), 'Invalid identity')
    if target == 'ghcr.io/hansereteriri/nexamall-cloud':
        require(permissions == {'contents': 'read', 'packages': 'write'}, 'Invalid hypothetical GHCR permissions')
    else:
        require(re.fullmatch(r'127\.0\.0\.1:[1-9][0-9]{3,4}/nm', target) and
                int(target.split(':')[1].split('/')[0]) <= 65535 and permissions == {'contents': 'read'},
                'Not a lab destination')
    return f'{target}/{service}:{revision}'


class Registry:
    def __init__(self, port):
        require(type(port) is int and 1024 <= port <= 65535, 'Invalid port')
        self.port = port
        self.root = f'127.0.0.1:{port}/nm'

    def tag(self, service, revision):
        return layout(self.root, service, revision, {'contents': 'read'})

    def request(self, service, version, body=None):
        require(service in SERVICES and re.fullmatch('([a-f0-9]{40}|sha256:[a-f0-9]{64})', version),
                'Invalid local manifest')
        conn = http.client.HTTPConnection('127.0.0.1', self.port, timeout=10)
        try:
            conn.request('GET' if body is None else 'PUT', f'/v2/nm/{service}/manifests/{version}',
                         body=body, headers={'Accept': ACCEPT, 'Content-Type': OCI})
            reply = conn.getresponse()
            require(reply.status == (200 if body is None else 201), f'Local registry status {reply.status}')
            data = reply.read() if body is None else body
            actual = digest(data)
            require(reply.getheader('Docker-Content-Digest') == actual and
                    (not version.startswith('sha256:') or actual == version), 'Manifest digest mismatch')
            return actual, json.loads(data)
        finally:
            conn.close()

    def blob(self, service, desc):
        require(service in SERVICES and re.fullmatch('sha256:[0-9a-f]{64}', desc['digest'])
                and 0 <= desc['size'] <= 256*1024*1024, 'Invalid layer descriptor')
        conn = http.client.HTTPConnection('127.0.0.1', self.port, timeout=60)
        try:
            conn.request('GET', f"/v2/nm/{service}/blobs/{desc['digest']}")
            response = conn.getresponse()
            require(response.status == 200, 'Registry blob unavailable')
            return response.read(desc['size']+1)
        finally:
            conn.close()

    def archive(self, path, service, revision, item):
        ref = self.check(service, revision, item)
        manifest, doc = self.request(service, item['manifest'])
        data = encode(doc)
        require(digest(data) == manifest == item['manifest'], 'Noncanonical manifest')
        # A local transport tag lets containerd index the descriptor. Workloads only use @sha256.
        tag = item['tag']
        descriptor = dict(mediaType=OCI, size=len(data), digest=manifest,
                          annotations={'io.containerd.image.name': tag,
                                       'org.opencontainers.image.ref.name': revision})
        written = set()
        with tarfile.open(path, 'x') as tar:
            def put(name, payload):
                entry = tarfile.TarInfo(name)
                entry.size = len(payload)
                tar.addfile(entry, io.BytesIO(payload))
                written.add(name)

            put('oci-layout', encode(dict(imageLayoutVersion='1.0.0')))
            put('index.json', encode(dict(schemaVersion=2, manifests=[descriptor])))
            put('blobs/sha256/' + manifest[7:], data)
            for desc in [doc['config'], *doc['layers']]:
                name = 'blobs/sha256/' + desc['digest'][7:]
                if name in written:
                    continue
                raw = self.blob(service, desc)
                require(len(raw) == desc['size'] and digest(raw) == desc['digest'], 'Changed OCI blob')
                put(name, raw)
        return ref

    def stage(self, service, image, revision):
        tag = self.tag(service, revision)
        require(image['name'] == f'nexamall/{service}:{revision}' and image['revision'] == revision,
                'Mixed revisions')
        actual = run('docker', 'image', 'inspect', '--format', '{{.Id}}', image['name'])
        require(actual == image['id'], 'Replaced local image')
        run('docker', 'tag', actual, tag)
        try:
            run('docker', 'push', tag, timeout=240)
        finally:
            run('docker', 'image', 'rm', tag)
        _, doc = self.request(service, revision)
        if 'manifests' in doc:
            amd, = [m for m in doc['manifests'] if m['platform']['os'] == 'linux'
                    and m['platform']['architecture'] == 'amd64']
            _, doc = self.request(service, amd['digest'])
        require(doc['config']['digest'] == actual and image['platform'] == 'linux/amd64', 'Image platform or ID')
        doc = normalize(doc)
        manifest, _ = self.request(service, revision, encode(doc))
        return dict(tag=tag, manifest=manifest, ref=tag.rsplit(':', 1)[0] + '@' + manifest, config=actual)

    def check(self, service, revision, item):
        tag = self.tag(service, revision)
        actual, doc = self.request(service, revision)
        require(item['tag'] == tag and item['manifest'] == actual and
                item['ref'] == tag.rsplit(':', 1)[0] + '@' + actual, 'Tag moved or unapproved digest')
        require(doc == normalize(doc) and doc['config']['digest'] == item['config'], 'Incorrect OCI config')
        return item['ref']


def normalize(doc):
    require(doc['schemaVersion'] == 2 and doc['mediaType'] in (OCI, DOCKER), 'Unsupported manifest')
    if doc['mediaType'] == DOCKER:
        require(doc['config']['mediaType'] == 'application/vnd.docker.container.image.v1+json' and
                all(l['mediaType'] == 'application/vnd.docker.image.rootfs.diff.tar.gzip' for l in doc['layers']),
                'Unexpected Docker layer')
        return dict(schemaVersion=2, mediaType=OCI, config=dict(doc['config'], mediaType='application/vnd.oci.image.config.v1+json'),
                    layers=[dict(l, mediaType='application/vnd.oci.image.layer.v1.tar+gzip') for l in doc['layers']])
    return doc


@contextmanager
def temporary():
    require(os.environ.get('GITHUB_ACTIONS') == 'true', 'Isolated Actions runner only')
    lab.preflight()
    name = 'nm-oci-' + secrets.token_hex(8)
    run('docker', 'pull', REGISTRY)
    cid = run('docker', 'run', '--detach', '--name', name, '--memory=384m', '--cpus=1',
              '-p', '127.0.0.1::5000', REGISTRY)
    try:
        port = run('docker', 'port', cid, '5000/tcp')
        require(re.fullmatch(r'127\.0\.0\.1:\d+', port), 'Registry not private')
        registry = Registry(int(port.split(':')[1]))
        for _ in range(30):
            connection = http.client.HTTPConnection('127.0.0.1', registry.port, timeout=2)
            try:
                connection.request('GET', '/v2/')
                if connection.getresponse().status == 200:
                    break
            except (OSError, http.client.HTTPException):
                pass
            finally:
                connection.close()
            sleep(1)
        else:
            raise RuntimeError('Local registry unavailable')
        yield registry, cid
    finally:
        require(run('docker', 'inspect', '--format', '{{.Name}}', cid) == '/' + name, 'Registry ownership')
        run('docker', 'rm', '-fv', cid)
        require(not run('docker', 'ps', '-aq', '--filter', 'id=' + cid), 'Registry cleanup')
