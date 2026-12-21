"""Only target the private local kind lab. Never fall back to ~/.kube/config."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

NAME = os.environ.get('NM_LAB', '')
if not re.fullmatch(r'nm6b-[a-f0-9]{8}', NAME):
    raise SystemExit('Set NM_LAB to a new nm6b-xxxxxxxx name (8 hex digits)')
HOME = Path(tempfile.gettempdir()) / NAME
CONFIG = str(HOME / 'config')
os.environ.update(KUBECONFIG=CONFIG, KIND_EXPERIMENTAL_DOCKER_NETWORK=NAME,
                  KIND_EXPERIMENTAL_PROVIDER='docker')
ROOT = Path(__file__).resolve().parents[2]
APPS = 'mall'
INFRA = 'infra'
SERVICES = ('inventory', 'trade', 'payment', 'channel')


def require(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def run(*args, data=None, private=False, timeout=300, binary=False):
    """Suppress diagnostics for operations handling secrets, even on failure."""
    p = subprocess.run(args, input=data.encode() if isinstance(data, str) else data,
                       capture_output=True, timeout=timeout)
    if p.returncode:
        detail = 'redacted' if private else p.stderr.decode(errors='replace')[-1200:]
        raise RuntimeError(f'{args[0]} failed ({p.returncode}): {detail}')
    return p.stdout if binary else p.stdout.decode().strip()


def k(*args, **opts):
    return run('kubectl', '--kubeconfig', CONFIG, '--context', 'kind-' + NAME, *args, **opts)


def get(resource, ns=APPS, *args):
    return json.loads(k('-n', ns, 'get', resource, *args, '-ojson'))


def apply(*objects, private=False):
    return k('apply', '--server-side', '-f', '-', private=private,
             data=json.dumps(dict(apiVersion='v1', kind='List', items=objects)))


def wait_for(test, reason, seconds=120):
    end = time.monotonic() + seconds
    while not test():
        require(time.monotonic() < end, reason)
        time.sleep(2)


def nodes():
    output = run('docker', 'ps', '-a', '--filter',
                 'label=io.x-k8s.kind.cluster=' + NAME, '--format', '{{.Names}} {{.ID}}', '--no-trunc')
    return dict(line.split() for line in output.splitlines())


def local_docker():
    host = os.environ.get('DOCKER_HOST') or run(
        'docker', 'context', 'inspect', '--format', '{{.Endpoints.docker.Host}}')
    require(host.startswith(('npipe:////./pipe/', 'unix:///')), 'Local Docker required')


def fingerprint():
    return hashlib.sha256(Path(CONFIG).read_bytes()).hexdigest()


def owned():
    local_docker()
    require(fingerprint() == (HOME / 'config.sha256').read_text(), 'Kubeconfig changed')
    ids = json.loads((HOME / 'nodes.json').read_text())
    require(len(ids) == 4 and ids == nodes(), 'Cluster ownership mismatch')
    return ids


def load_images(*images):
    owned()
    for image in images:
        run('docker', 'image', 'inspect', image)
    print('Loading', *images)
    run('kind', 'load', 'docker-image', '--name', NAME, *images, timeout=600)
