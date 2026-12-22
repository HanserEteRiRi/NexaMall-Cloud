"""Build and scan an isolated local image after Verify's identity gate."""
import json

from gateway_smoke import smoke
from identity_image import REPORTS, build, scan_service


if __name__ == '__main__':
    summary = dict(status='incomplete', baseline='M7-B')
    try:
        image = summary['image'] = build('gateway')
        scan_service('gateway', image, summary)
        summary['runtime'] = smoke(image['id'])
        summary['status'] = 'passed'
        print('Gateway', image, summary['runtime'], summary['versions'], summary['gateway'])
        print('HIGH across all reports', len(summary['high']),
              'outside M7-B baseline', sum(not row['in_m7_b'] for row in summary['high']))
    finally:
        (REPORTS / 'gateway-gate.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
