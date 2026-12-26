"""Recompute the M7-E report from unpacked Verify artifacts. Run with Python 3.11+."""
import hashlib
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / 'scripts'))
import identity_image as gate
from merchant_image import compare_to_d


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
        snappy = [p['version'] for p in document['components'] if p['name'] == 'snappy-java']
        assert set(snappy) == ({'1.1.10.9'} if service in ('java', 'payment', 'trade') else set())
        assert not any(v['VulnerabilityID'] in ('CVE-2026-108106', 'CVE-2026-93451', 'CVE-2026-93452')
                       for r in scan['Results'] for v in r.get('Vulnerabilities', []))
        tomcat = [p for p in document['components'] if p['name'].startswith('tomcat-embed-')]
        assert all(p['version'] == '11.0.29' for p in tomcat)
        if service in ('inventory', 'java'):
            assert {p['name'] for p in tomcat} == {'tomcat-embed-' + k for k in ('core', 'el', 'websocket')}
    assert gate.high_delta(scans) == g['high']
    assert g['baseline'] == 'M7-D' and compare_to_d(g['high']) == g['delta']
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
    assert g['runtime']['migrations'] == 11 and g['runtime']['categories'] == 3
    compose = sorted(f for f in (report.parent / 'images').glob('*.txt') if f.stat().st_size)
    assert [f.stem for f in compose] == ['both', 'm3', 'm4', 'single']
    files = sorted(report.glob('*.json')) + compose + [quality]
    return dict(compose=[p.stem for p in compose], coverage=coverage, gate=g,
                gateway={k: edge[k] for k in ('versions', 'image', 'runtime')},
                identity={k: identity[k] for k in ('versions', 'image', 'runtime')},
                sha256={p.name: hashlib.sha256(p.read_bytes()).hexdigest() for p in files})


def check_counts(ci):
    counts = ' '.join(ci['counts'])
    assert ci['marker_hits'] == 0 and ci['lines'] > 0
    for expected in ('Ran 131 tests', 'prior 141, new 16, total 157, skipped 0, output markers 0',
                     'M7-E access new=1 existing=1 devices=4 wrongRecipient=2 late=1 revoked=1 expired=1',
                     'accept=2 sameKey=2 otherKeyConflicts=2 employments=2 grants=2',
                     'M7-E races queuedPairs=5 accept=200/409 cancel=200/409 resend=200/404',
                     'edit=200/409 remove=200/404 outage=503 rollback=503 unread=1 restarts=2',
                     'staffAccounts=2 tenures=1 invitations=6 accepted=2 grants=2 activeGrants=1',
                     'M7-E rights devices=2 renewed=2 writeFirst=200/200 revokeFirst=200/403',
                     'deniedReplaysAfterLeave=8 shopAuditsA=4 shopAuditsC=2 shopAuditsB=2 roleProofs=9 buyer=200',
                     'M5 baseline 62/62', 'initialDenials=4 unassigned=403 authorized=200',
                     'waiters=2+2 winners=REJECTED,APPROVED conflicts=2 unreadResponses=1 restarts=1',
                     'versions=4+1 decisions=5 notifications=5 proprietors=2 entitlements=3 shops=4',
                     'audits=3+1 afterLift=PAUSED siblingsOpen=2 admittedBeforeLogout=200',
                     'revokedWrites=2 offlineWrite=503 deniedSnapshots=17 changed=0',
                     'closures=3 dualReads=6 replays=3 auditRows=5 riskBefore=1 riskAfter=0'):
        assert expected in counts, expected


if __name__ == '__main__':
    archived = json.loads(Path(__file__).with_name('summary.json').read_text(encoding='utf-8'))
    data = evidence(Path(sys.argv[1]), archived['gate']['image']['revision'])
    assert all(archived[k] == v for k, v in data.items())
    check_counts(archived['ci'])
    high = data['gate']['high']
    print('Matched reports', len(data['sha256']), 'HIGH', len(high), 'new', len(data['gate']['delta']['added']))
    print('Merchant', data['coverage']['merchant'], data['gate']['runtime'])
