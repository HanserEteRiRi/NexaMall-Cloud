"""Recompute the M7-C report from unpacked Verify artifacts. Run with Python 3.11+."""
import hashlib
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'scripts'))
import identity_image as gate


def evidence(source, revision):
    report = source / ('images-' + revision) / 'supply'
    quality = next((source / ('quality-' + revision)).rglob('summary.json'))
    coverage = gate.read(quality)
    assert not coverage['missing'] and all(coverage[s]['child_lines'] > 0 for s in
                                          (*gate.SERVICES, 'identity', 'gateway'))
    g = gate.read(report / 'gateway-gate.json')
    identity = gate.read(report / 'identity-gate.json')
    assert identity['status'] == g['status'] == 'passed'
    assert identity['scanner'] == g['scanner']
    scans = {s: gate.read(report / (s + '-scan.json')) for s in (*gate.SERVICES, 'java', 'identity', 'gateway')}
    for service, scan in scans.items():
        assert gate.assess(scan, service != 'java') == g[service] and not g[service]['blocking']
    assert gate.high_delta(scans) == g['high']
    for name, item in [('gateway', g), ('identity', identity)]:
        assert item['image']['revision'] == revision
        assert scans[name]['Metadata']['ImageID'] == item['image']['id']
        cdx = gate.read(report / (name + '.cdx.json'))
        assert gate.check_bom(item['image'], *gate.bom(report / 'java.json'), cdx, name) == item['versions']
        runtime = item['runtime']
        assert runtime['uid'] == 10001 and runtime['pid1'] == 'java' and not runtime['mounts']
    assert identity['runtime']['migrations'] == 9 and identity['runtime']['health'] == 200
    assert g['runtime']['buyer_status'] == 401 and g['runtime']['submit'] == 404 and g['runtime']['network'] == 'none'
    compose = sorted(f for f in (report.parent / 'images').glob('*.txt') if f.stat().st_size)
    assert [f.stem for f in compose] == ['both', 'm3', 'm4', 'single']
    files = sorted(report.glob('*.json')) + compose + [quality]
    return dict(compose=[p.stem for p in compose], coverage=coverage, gate=g,
                identity={k: identity[k] for k in ('versions', 'image', 'runtime')},
                sha256={p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in files})


if __name__ == '__main__':
    archived = json.loads(Path(__file__).with_name('summary.json').read_text(encoding='utf-8'))
    data = evidence(Path(sys.argv[1]), archived['gate']['image']['revision'])
    assert all(archived[k] == v for k, v in data.items())
    high = data['gate']['high']
    print('Matched reports', len(data['sha256']), 'HIGH', len(high), 'new', sum(not v['in_m7_b'] for v in high))
    print('Gateway', data['coverage']['gateway'], data['gate']['runtime'])
