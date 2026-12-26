"""Recompute M7-F1 from four unpacked Verify and Web artifacts, Python 3.11+."""
from collections import Counter, defaultdict
import hashlib
import json
from pathlib import Path
import re
import runpy
import struct
import sys

HERE = Path(__file__).resolve().parent
WEB = HERE.parents[2] / 'web'
if not __debug__:
    raise RuntimeError('Run without -O to enable evidence checks')


def read(path):
    return json.loads(path.read_bytes())


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inventory(supply):
    lock = WEB / 'package-lock.json'
    sha = digest(lock)
    assert (supply / 'package-lock.sha256').read_bytes() == f'{sha}  package-lock.json\n'.encode()
    document = read(lock)
    assert document['lockfileVersion'] == 3
    packages = document['packages']
    direct = {k: packages[''][k] for k in ('dependencies', 'devDependencies')}
    groups = {'runtime': [], 'build': []}
    for path, pkg in packages.items():
        if 'node_modules/' not in path or pkg.get('link'):
            continue
        assert pkg['version'] and pkg['integrity'], path
        row = {k: pkg[k] for k in ('version', 'integrity', 'license', 'os', 'cpu') if k in pkg}
        row.update(path=path, name=pkg.get('name', path.rsplit('node_modules/', 1)[1]),
                   optional=bool(pkg.get('optional') or pkg.get('devOptional')),
                   devOptional=bool(pkg.get('devOptional')))
        groups['build' if pkg.get('dev') else 'runtime'].append(row)
    assert all(groups.values())
    assert read(supply / 'dependencies.json') == dict(sha256=sha, direct=direct, **groups)
    return sha, {k: len(v) for k, v in groups.items()}


def audit_gate(supply, sha):
    audit = read(supply / 'audit.json')
    assert audit['auditReportVersion'] == 2
    metadata = audit['metadata']
    assert metadata['dependencies']['total'] > 0
    findings = audit['vulnerabilities']
    levels = ('info', 'low', 'moderate', 'high', 'critical')
    severity = dict.fromkeys(levels, 0)
    fixable = {'high': [], 'critical': []}
    for name, item in findings.items():
        level = item['severity']
        severity[level] += 1
        assert item['name'] == name
        if level in fixable and item['fixAvailable'] is not False:
            fix = item['fixAvailable']
            assert fix is True or isinstance(fix, dict) and fix['version']
            fixable[level].append(name)
    severity['total'] = len(findings)
    assert severity == metadata['vulnerabilities']
    blocking = sorted(fixable['critical'] + fixable['high'])
    gate = read(supply / 'gate.json')
    assert gate == dict(sha256=sha, node='v26.15.0', npm='npm/11.21.3',
                        severity=severity, fixable=fixable, blocking=blocking)
    assert not blocking, blocking
    return gate, metadata['dependencies']


def web_evidence(supply, views):
    sha, sizes = inventory(supply)
    gate, dependencies = audit_gate(supply, sha)
    expected = {f'{site}-{page}.png': size
                for site in ('buyer-zh-CN', 'merchant-ja', 'platform-en')
                for page, size in [('entry', [1440, 900]), ('login', [1280, 800])]}
    assert {p.name for p in views.iterdir()} == set(expected)
    for name, size in expected.items():
        data = (views / name).read_bytes()
        assert data.startswith(b'\x89PNG\r\n\x1a\n\0\0\0\rIHDR') and data.endswith(b'IEND\xaeB`\x82'), name
        assert list(struct.unpack('>II', data[16:24])) == size, name
    files = [supply / f for f in ('package-lock.sha256', 'dependencies.json', 'audit.json', 'gate.json')]
    files.extend(views / name for name in expected)
    return dict(gate=gate, dependencies=dependencies, **sizes, views=expected,
                sha256={f.name: digest(f) for f in files})


def evidence(source, revision):
    source = Path(source)
    verify = runpy.run_path(str(HERE.parent / 'm7-e' / 'recheck.py'))
    data = verify['evidence'](source, revision)
    data['web'] = web_evidence(source / ('web-supply-' + revision), source / ('web-views-' + revision))
    return data


def check_counts(ci, web_ci):
    for run in (ci, web_ci):
        assert run['marker_hits'] == 0 and run['lines'] > 0
        if 'conclusion' in run:
            assert run['conclusion'] == 'success'
    # Verify changed its Java baseline after M7-E. Check the real F1 lines directly.
    for marker in ('Ran 131 tests', 'M7-F1 prior 157, new 6, total 163, skipped 0, output markers 0',
                   'M5 baseline 62/62', 'M7-E access new=1 existing=1 devices=4',
                   'M7-E races queuedPairs=5', 'M7-E rights devices=2 renewed=2',
                   'writeFirst=200/200 revokeFirst=200/403', 'closures=3 dualReads=6 replays=3'):
        assert any(marker in line for line in ci['counts']), marker
    lines = web_ci['counts']
    assert 'Manual lab: 3 portals, 1 invitation, 0 queued' in web_ci['delivery']
    assert 'Lab stopped. Five loopback ports released.' in web_ci['delivery']
    assert any(re.fullmatch(r'Static files checked [1-9][0-9]* markers 0', line) for line in web_ci['delivery'])
    assert re.fullmatch(r'Chromium [\d.]+ portals=3 refresh=3 history=3 unknown=3 interrupted=3', lines[0])
    values = defaultdict(list)
    for line in lines[1:]:
        match = re.fullmatch(r'pc count ([a-z][a-z_-]{0,39})=([0-9]{1,5})', line)
        assert match and not match[1].startswith('failure-'), line
        values[match[1]].append(int(match[2]))
    # Smoke observes the main tab only. Both buyer and merchant refresh and
    # recheck their session after a sibling tab returns from device management.
    for key, results in {'signin': [200, 200, 401], 'renewed': [1, 1], 'retained': [1, 1],
                         'stale-devices': [0, 0], 'parallel-tabs': [2, 2], 'exchange': [200] * 4,
                         'authorize': [302] * 4, 'jwks': [200] * 4, 'gateway': [401] * 3 + [200] * 6,
                         'account-stage': [1, 2, 3], 'mail-login': [1, 1]}.items():
        assert Counter(values[key]) == Counter(results), (key, values[key])
    expected = {'cors-denied': 3, 'csrf-rejected': 3, 'csrf-checked': 3, 'closed-routes': 4,
                'glyphs': 12, 'layouts': 72, 'safe-images': 6, 'unbound': 401, 'siblings-active': 2,
                'reset-revoked': 2, 'interrupted': 3, 'privacy-errors': 0, 'privacy-pages': 3}
    expected.update(dict.fromkeys(('renamed', 'invited', 'remote-revoked', 'late-read-discarded',
                                   'old-password-denied', 'optional-factor', 'origin-denied',
                                   'expired-recovery', 'switched-account', 'reconnected', 'offline-safe'), 1))
    for area in ('buyer', 'merchant', 'platform'):
        expected[area + '-active'] = 1
        for op in ('authorize', 'token', 'jwks', 'status'):
            observed = values[area + '-' + op]
            assert len(observed) == 1 and observed[0] > 0, (area, op)
    for key, result in expected.items():
        assert values[key] == [result], (key, values[key])
    assert len(values['privacy-history']) == 1 and values['privacy-history'][0] >= 3
    assert len(values['privacy-console']) == 1


if __name__ == '__main__':
    archive = read(HERE / 'summary.json')
    check_counts(archive['ci'], archive['web_ci'])
    data = evidence(sys.argv[1], archive['gate']['image']['revision'])
    for key, value in data.items():
        assert archive[key] == value, key
    print('Matched Verify files', len(data['sha256']), 'HIGH', len(data['gate']['high']),
          'Web files', len(data['web']['sha256']), 'npm', data['web']['gate']['severity'])
