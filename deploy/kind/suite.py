"""All M6-D checks on the exact same four image IDs, with one owned cluster at a time."""
import json
import os
import shutil
import subprocess
import sys
import time

import cluster
import lab
from lab import ROOT, HOME, require
from migrate import REV, verify_images
import scaling

OUT = ROOT / 'target/lab'
CASES = {
    'keda': [('keda.py',)],
    'hpa': [('hpa.py',)],
    'fault': [('observe.py', '--fault')],
    'observe': [('observe.py',)],
    'baseline': [('baseline.py',)],
    'recovery': [('balance.py',), ('takeover.py',)]
}


def execute(*args):
    subprocess.run([sys.executable, '-B', *args], cwd=ROOT, check=True)


def images():
    verify_images()
    return {s: json.loads((ROOT / 'target/images' / (s + '.json')).read_text())['id'] for s in lab.SERVICES}


def run_case(name, evidence):
    lab.preflight(cold=True)
    require(not HOME.exists() and not lab.nodes(), 'Expected an unused dedicated lab')
    require(images() == evidence['images'], 'Application image changed')
    print('::group::Clean install', name, flush=True)
    start = time.monotonic()
    row = evidence['runs'][name] = dict(removed=False, passed=False, start_ms=scaling.stamp(),
                                        available_gib=round(lab.headroom(), 2),
                                        disk_gib=round(shutil.disk_usage(ROOT).free / 2**30, 2))
    try:
        execute('deploy/kind/accept.py', '--install')
        for script, *opts in CASES[name]:
            execute('deploy/kind/' + script, *opts)
        if name != 'recovery':
            raw = OUT / (('observe' if name == 'fault' else name) + '.json')
            require(json.loads(raw.read_text(encoding='utf-8'))['revision'] == REV, 'Result revision mismatch')
            if name == 'fault':
                raw.rename(OUT / 'fault.json')
        row['passed'] = True
    except subprocess.CalledProcessError:
        if (HOME / 'nodes.json').is_file():
            lab.owned()
            for namespace in ('mall', 'infra', 'observe', 'keda', 'kube-system'):
                print(lab.k('-n', namespace, 'get', 'pods,hpa'), flush=True)
            print(lab.k('get', 'apiservice'), flush=True)
        raise
    finally:
        if (HOME / 'nodes.json').is_file():
            cluster.delete()
            row['removed'] = not HOME.exists()
        row['seconds'] = round(time.monotonic() - start, 2)
        scaling.save('suite', evidence)
        print('::endgroup::', flush=True)
    require(row['removed'], 'Unconfirmed cleanup')


def main():
    require(lab.single_node() and os.environ.get('GITHUB_ACTIONS') == 'true', 'Disposable Actions only')
    lab.preflight(cold=True)
    require(not OUT.exists() or not any(OUT.iterdir()), 'Nonempty experiment output')
    evidence = dict(revision=REV, images=images(), node=cluster.NODE, calico_sha256=cluster.SHA,
                    cpus=os.cpu_count(), runs={}, processes={})
    for name in CASES:
        run_case(name, evidence)
    for name in ('workers', 'due', 'takeover', 'early'):
        lab.preflight()
        require(images() == evidence['images'], 'Application image changed')
        start = time.monotonic()
        execute('scripts/verify_' + name + '.py')
        evidence['processes'][name] = dict(seconds=round(time.monotonic() - start, 2), passed=True)
        scaling.save('suite', evidence)
    execute('scripts/lab_report.py', str(OUT))


if __name__ == '__main__':
    main()
