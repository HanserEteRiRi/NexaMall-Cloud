"""Run the existing release gate on the exact images used by kind, independent of target/images."""
import json
import shutil
import sys

from lab import ROOT, SERVICES, headroom, owned, single_node, require, run
from migrate import REV, image

sys.path.insert(0, str(ROOT / 'scripts'))
import scan


def recheck():
    workers = [node for node in owned() if single_node() or not node.endswith('-control-plane')]
    loaded = {}
    for node in workers:
        result = json.loads(run('docker', 'exec', node, 'crictl', 'images', '-o', 'json'))
        loaded[node] = {tag: item['id'] for item in result['images'] for tag in item.get('repoTags') or []}
    require(headroom() >= 8, 'Pause before scanning: low memory')
    require(not run('git', '-C', str(ROOT), 'diff', '--name-only', REV, '--', 'pom.xml', '*/pom.xml',
                    '*/src/*', 'Dockerfile'), 'Rebuild and review changed inputs before comparing')
    scan.REPORTS = ROOT / 'target/kind-scan'
    scan.OUTPUT = scan.REPORTS / 'images'
    scan.OUTPUT.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(ROOT / 'target/supply/java.json', scan.REPORTS / 'java.json')
    for service in SERVICES:
        name = image(service)
        info = json.loads(run('docker', 'image', 'inspect', name))[0]
        require(info['Config']['Labels']['org.opencontainers.image.revision'] == REV, 'Wrong revision')
        for node, tags in loaded.items():
            require(tags.get('docker.io/' + name) == info['Id'], 'Image mismatch on ' + node)
        (scan.OUTPUT / (service + '.json')).write_text(
            json.dumps(dict(id=info['Id'], name=name, revision=REV)))
    summary = {'status': 'incomplete'}
    try:
        scan.self_test()
        summary['status'] = scan.scan(summary)
    finally:
        (scan.REPORTS / 'gate.json').write_text(json.dumps(summary, indent=2))
    require(summary['status'] == 'passed', 'Fixable critical finding')


if __name__ == '__main__':
    recheck()
