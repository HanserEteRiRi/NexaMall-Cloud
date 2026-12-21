"""Only target the private local kind lab. Never fall back to ~/.kube/config."""
import ctypes
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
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


def single_node():
    return os.environ.get('GITHUB_ACTIONS') == 'true' and os.environ.get('NM_TOPOLOGY') == 'single'


def owned():
    local_docker()
    require(fingerprint() == (HOME / 'config.sha256').read_text(), 'Kubeconfig changed')
    ids = json.loads((HOME / 'nodes.json').read_text())
    require(len(ids) == (1 if single_node() else 4) and ids == nodes(), 'Cluster ownership mismatch')
    return ids


def headroom():
    if os.name != 'nt':
        for row in Path('/proc/meminfo').read_text().splitlines():
            if row.startswith('MemAvailable:'):
                return int(row.split()[1]) / (1 << 20)
        raise RuntimeError('Cannot check Linux memory')
    # MEMORYSTATUSEX has two DWORD fields followed by eight-byte counters.
    status = ctypes.create_string_buffer(64)
    ctypes.c_uint32.from_buffer(status).value = len(status)
    require(ctypes.windll.kernel32.GlobalMemoryStatusEx(status), 'Cannot check Windows memory')
    return ctypes.c_uint64.from_buffer(status, 16).value / (1 << 30)


def docker_disk():
    if os.name == 'nt':
        data = Path(os.environ['LOCALAPPDATA']) / 'Docker/wsl'
        paths = [data / 'data/ext4.vhdx', data / 'disk/docker_data.vhdx']
        disk = next((p for p in paths if p.is_file()), None)
        require(disk, 'Cannot identify Docker data volume')
        return disk.parent
    local_docker()
    return Path(run('docker', 'info', '--format', '{{.DockerRootDir}}'))


def preflight(cold=False):
    def check(path, minimum):
        free = shutil.disk_usage(path).free / (1 << 30)
        require(free >= minimum, f'Insufficient disk on {path}: {free:.1f} GiB, need {minimum}')

    require(headroom() >= 8, 'Low memory: need 8 GiB available')
    check(ROOT, 5)
    check(tempfile.gettempdir(), 5)
    check(docker_disk(), (14 if single_node() else 30) if cold else 5)


def guarded(args, stdin=None):
    preflight()
    free = headroom()
    print(args[:2], f'available {free:.1f} GiB', flush=True)
    require(free >= 8, 'Pause image transfer: less than 8 GiB available')
    with subprocess.Popen(args, stdin=stdin, stdout=subprocess.DEVNULL) as proc:
        deadline = time.monotonic() + 600
        while proc.poll() is None:
            if headroom() < 5 or time.monotonic() > deadline:
                proc.terminate()
                raise RuntimeError('Image transfer stopped: memory pressure or timeout')
            time.sleep(1)
        require(proc.returncode == 0, 'Image transfer failed')


def load_images(*images, control=False):
    # Export shared layers once. Stream from disk to one node at a time.
    targets = [n for n in owned() if control or single_node() or not n.endswith('-control-plane')]
    ids = dict(zip(images, run('docker', 'image', 'inspect', '--format', '{{.Id}}',
                               *images).splitlines(), strict=True))

    def reference(tag):
        if '/' in tag and '.' in tag.split('/', 1)[0]:
            return tag
        return 'docker.io/' + ('' if '/' in tag else 'library/') + tag

    def missing(node):
        actual = json.loads(run('docker', 'exec', node, 'crictl', 'images', '-o', 'json'))
        tags = {tag: item['id'] for item in actual['images'] for tag in item.get('repoTags') or []}
        return [tag for tag, digest in ids.items() if tags.get(reference(tag)) != digest]

    pending = {node: todo for node in targets if (todo := missing(node))}
    if not pending:
        return
    with tempfile.TemporaryDirectory() as tmp:
        require(shutil.disk_usage(tmp).free > 5 * (1 << 30), 'Insufficient temporary disk space')
        archive = Path(tmp) / 'images.tar'
        needed = sorted(set().union(*pending.values()))
        guarded(['docker', 'save', '-o', str(archive), *needed])
        for node in pending:
            print('Importing', *needed, 'to', node, flush=True)
            with archive.open('rb') as stream:
                guarded(['docker', 'exec', '-i', node, 'ctr', '-n', 'k8s.io', 'images',
                         'import', '--snapshotter=overlayfs', '-'], stdin=stream)
            require(not missing(node), f'Image verification failed on {node}')
