"""Build and scan an isolated local image after Verify's gateway gate."""
import json

from merchant_smoke import smoke
from identity_image import REPORTS, build, scan_service


if __name__ == '__main__':
    summary = dict(status='incomplete', baseline='M7-C')
    try:
        image = summary['image'] = build('merchant')
        scan_service('merchant', image, summary)
        summary['runtime'] = smoke(image['id'])
        summary['status'] = 'passed'
        print('Merchant', image, summary['runtime'], summary['versions'], summary['merchant'])
        print('HIGH across all reports', len(summary['high']),
              'outside M7-C baseline', sum(not row['in_m7_c'] for row in summary['high']))
    finally:
        (REPORTS / 'merchant-gate.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
