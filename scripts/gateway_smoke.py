"""Gateway image check with only loopback, no upstreams or host mounts."""
import base64
import io
import json
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile


def bundle(directory, role='gateway'):
    # Never include the CA key or identity signing key in the archive.
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode='w') as archive:
        for name in ('', 'ca.pem', 'cert.pem', 'key.pem'):
            item = tarfile.TarInfo(role + '-tls/' + name)
            item.uid = item.gid = 10001
            if not name:
                item.type = tarfile.DIRTYPE
                item.mode = 0o700
                archive.addfile(item)
            else:
                content = (directory / name).read_bytes()
                item.mode = 0o400
                item.size = len(content)
                archive.addfile(item, io.BytesIO(content))
    return data.getvalue()


def credentials(role='gateway'):
    usage = {'gateway': 'clientAuth', 'merchant': 'clientAuth,serverAuth'}[role]
    with tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)

        def openssl(*args):
            return subprocess.run(['openssl', *args], cwd=directory, timeout=30, check=True,
                                  capture_output=True).stdout

        for key in ('root.key', 'key.pem', 'identity.key'):
            openssl('genpkey', '-algorithm', 'RSA', '-pkeyopt', 'rsa_keygen_bits:2048', '-out', key)
        openssl('req', '-new', '-x509', '-key', 'root.key', '-days', '1', '-subj', '/CN=Smoke',
                '-addext', 'basicConstraints=critical,CA:TRUE', '-out', 'ca.pem')
        openssl('req', '-new', '-key', 'key.pem', '-subj', f'/CN={role}.test', '-out', 'leaf.csr')
        (directory / 'leaf.ext').write_text('basicConstraints=critical,CA:FALSE\n'
                                             f'subjectAltName=DNS:{role}.test,IP:127.0.0.1\n'
                                             f'extendedKeyUsage={usage}\n', encoding='ascii')
        openssl('x509', '-req', '-in', 'leaf.csr', '-CA', 'ca.pem', '-CAkey', 'root.key',
                '-set_serial', '2', '-days', '1', '-extfile', 'leaf.ext', '-out', 'cert.pem')
        public = openssl('pkey', '-in', 'identity.key', '-pubout', '-outform', 'DER')
        return base64.b64encode(public).decode('ascii'), bundle(directory, role)


PROBE = r"""
test "$(stat -c %u:%a /gateway-tls/key.pem)" = 10001:400
probe() {
    local proto code reason
    exec 3<>/dev/tcp/127.0.0.1/9080
    printf 'GET %s HTTP/1.1\r\nHost: 127.0.0.1:9080\r\nConnection: close\r\n\r\n' "$1" >&3
    read -r -t 8 proto code reason <&3
    exec 3>&-
    test "$proto" = HTTP/1.1
    test "$code" = "$2"
}
for i in {1..60}; do
    if (exec 3<>/dev/tcp/127.0.0.1/9080); then break; fi
    sleep 1
done
probe /api/buyer/status 401
probe /submit 404
"""


def docker(*args, **options):
    return subprocess.run(['docker', *args], timeout=90, check=True,
                          capture_output=True, **options).stdout.decode().strip()


def smoke(image_id):
    public, archive = credentials()
    cid = docker('create', '--pull=never', '--network', 'none', '-e', 'NM_TLS_DIR=/gateway-tls',
                 '-e', 'IDENTITY_PUBLIC_KEY', image_id, env=dict(os.environ, IDENTITY_PUBLIC_KEY=public))
    try:
        docker('cp', '-a', '-', cid + ':/', input=archive)
        docker('start', cid)
        docker('exec', cid, 'bash', '-ec', PROBE)
        runtime = json.loads(docker('inspect', cid))[0]
        processes = docker('top', cid, '-eo', 'pid,uid,comm').splitlines()
        state = runtime['State']
        if not (runtime['Image'] == image_id and runtime['Mounts'] == [] and
                runtime['HostConfig']['NetworkMode'] == 'none' and state['Running'] and
                runtime['Config']['User'] == '10001:10001' and
                [str(state['Pid']), '10001', 'java'] in [line.split() for line in processes]):
            raise ValueError('Unexpected gateway runtime')
        return dict(uid=10001, pid1='java', mounts=[], network='none', buyer_status=401, submit=404)
    finally:
        docker('rm', '-fv', cid)
