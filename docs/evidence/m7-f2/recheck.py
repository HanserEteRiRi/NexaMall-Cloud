"""Check M7-F2 against five unpacked Verify and Web artifacts with Python 3.11+."""
from collections import defaultdict
from pathlib import Path
import json
import re
import runpy
import struct
import sys

HERE = Path(__file__).resolve().parent
F1 = runpy.run_path(str(HERE.parent / 'm7-f1' / 'recheck.py'))
VIEWS = ('buyer-detail', 'buyer-empty', 'platform-risk', 'platform-denied',
         'merchant-validation', 'merchant-stores')


def evidence(source, revision):
    data = F1['evidence'](source, revision)
    directory = Path(source) / ('web-business-' + revision)
    assert {p.name for p in directory.iterdir()} == {f'{name}.png' for name in VIEWS}
    images = {}
    for name in VIEWS:
        image = directory / (name + '.png')
        raw = image.read_bytes()
        assert raw.startswith(b'\x89PNG\r\n\x1a\n\0\0\0\rIHDR') and raw.endswith(b'IEND\xaeB`\x82')
        width, height = struct.unpack('>II', raw[16:24])
        assert width == 1440 and height >= 900
        images[name] = dict(width=width, height=height, sha256=F1['digest'](image))
    assert len({image['sha256'] for image in images.values()}) == len(VIEWS)
    return dict(**data, business=images)


def check_counts(ci, web_ci):
    F1['check_counts'](ci, web_ci)
    assert 'M7-F2 prior 163, new 6, total 169, skipped 0, output markers 0' in ci['counts']
    assert len([line for line in ci['counts'] if line.startswith('F2 cursor ')]) == 4
    delivery = web_ci['delivery']
    assert any(re.search(r'\b87 passed \(87\)', line) for line in delivery)
    assert 'Business lab: combined services stopped' in delivery
    assert delivery.count('Lab stopped. Five loopback ports released.') == 3
    counts = defaultdict(list)
    for line in web_ci['counts']:
        if line.startswith('pc count '):
            key, value = line[9:].split('=')
            counts[key].append(int(value))
    expected = {'exact-long': 1, 'order-pages': 2, 'order-total': 19500, 'order-shops': 2,
                'reader-restored': 1, 'unbound-empty': 1, 'orders-revoked': 401,
                'ordinary-denied': 1, 'review-conflict': 409, 'historical-proof': 1,
                'settlement-unknown': 409, 'paused-after-unfreeze': 1, 'archive-switch': 2,
                'applications': 4, 'notices': 4, 'opened': 2, 'operating-audits': 4, 'reviewers': 2,
                'late-sources': 1, 'same-name-isolated': 2, 'dual-stores': 2, 'role-sources': 2,
                'operating-sources': 2, 'resend-old': 404, 'wrong-recipient': 404,
                'accepted-twice': 409, 'stale-write': 403, 'ended-devices': 2,
                'role-changed': 409, 'rehired-generation': 2, 'invitation-privacy': 2,
                'accepted-offers': 4, 'revoked-offers': 4, 'retained-readers': 2}
    expected.update({'views-' + view: 9 for view in VIEWS})
    for name, value in expected.items():
        assert counts[name] == [value], (name, counts[name])
    assert counts['trade-writes'] == [0, 0]


if __name__ == '__main__':
    snapshot = json.loads((HERE / 'summary.json').read_bytes())
    check_counts(snapshot['ci'], snapshot['web_ci'])
    result = evidence(Path(sys.argv[1]), snapshot['gate']['image']['revision'])
    for key, value in result.items():
        assert snapshot[key] == value, key
    print('Matched Verify files', len(result['sha256']), 'HIGH', len(result['gate']['high']),
          'Web files', len(result['web']['sha256']), 'Business screenshots', len(result['business']))
