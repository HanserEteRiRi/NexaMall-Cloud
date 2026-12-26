"""Recompute the M7-D report from unpacked Verify artifacts. Run with Python 3.11+."""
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
                                          (*gate.SERVICES, 'identity', 'gateway', 'merchant'))
    edge = gate.read(report / 'gateway-gate.json')
    g = gate.read(report / 'merchant-gate.json')
    identity = gate.read(report / 'identity-gate.json')
    assert identity['status'] == edge['status'] == g['status'] == 'passed'
    assert identity['scanner'] == edge['scanner'] == g['scanner']
    scans = {s: gate.read(report / (s + '-scan.json')) for s in (*gate.SERVICES, 'java', 'identity', 'gateway', 'merchant')}
    for service, scan in scans.items():
        assert gate.assess(scan, service != 'java') == g[service] and not g[service]['blocking']
        assert not any(v['VulnerabilityID'] == 'CVE-2026-118028' for r in scan['Results']
                       for v in r.get('Vulnerabilities', []))
        document = gate.read(report / ('java.json' if service == 'java' else service + '.cdx.json'))
        tomcat = [p for p in document['components'] if p['name'].startswith('tomcat-embed-')]
        assert all(p['version'] == '11.0.29' for p in tomcat)
        if service in ('inventory', 'java'):
            assert {p['name'] for p in tomcat} == {'tomcat-embed-' + k for k in ('core', 'el', 'websocket')}
    assert gate.high_delta(scans) == g['high']
    for name, item in [('merchant', g), ('gateway', edge), ('identity', identity)]:
        assert item['image']['revision'] == revision
        assert scans[name]['Metadata']['ImageID'] == item['image']['id']
        cdx = gate.read(report / (name + '.cdx.json'))
        assert gate.check_bom(item['image'], *gate.bom(report / 'java.json'), cdx, name) == item['versions']
        runtime = item['runtime']
        assert runtime['uid'] == 10001 and runtime['pid1'] == 'java' and not runtime['mounts']
    assert identity['runtime']['migrations'] == 10 and identity['runtime']['health'] == 200
    assert edge['runtime']['buyer_status'] == 401 and edge['runtime']['submit'] == 404
    assert edge['runtime']['network'] == 'none' and g['runtime']['network'] == 'shared-loopback'
    assert g['runtime']['migrations'] == 6 and g['runtime']['categories'] == 3
    compose = sorted(f for f in (report.parent / 'images').glob('*.txt') if f.stat().st_size)
    assert [f.stem for f in compose] == ['both', 'm3', 'm4', 'single']
    files = sorted(report.glob('*.json')) + compose + [quality]
    return dict(compose=[p.stem for p in compose], coverage=coverage, gate=g,
                gateway={k: edge[k] for k in ('versions', 'image', 'runtime')},
                identity={k: identity[k] for k in ('versions', 'image', 'runtime')},
                sha256={p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in files})


if __name__ == '__main__':
    archived = json.loads(Path(__file__).with_name('summary.json').read_text(encoding='utf-8'))
    data = evidence(Path(sys.argv[1]), archived['gate']['image']['revision'])
    assert all(archived[k] == v for k, v in data.items())
    high = data['gate']['high']
    print('Matched reports', len(data['sha256']), 'HIGH', len(high), 'new', sum(not v['in_m7_c'] for v in high))
    print('Merchant', data['coverage']['merchant'], data['gate']['runtime'])
