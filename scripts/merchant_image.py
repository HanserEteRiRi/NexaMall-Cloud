"""Build and scan an isolated local image after Verify's gateway gate."""
import json

from merchant_smoke import smoke
from identity_image import REPORTS, ROOT, build, read, require, scan_service


def compare_to_d(rows):
    """Keep historical HIGH reports reproducible, including their original annotations."""
    previous = read(ROOT / 'docs/evidence/m7-d/summary.json')['gate']['high']
    fields = ('vulnerability', 'component', 'installed', 'fixed')

    def keys(findings):
        return {tuple(row[field] for field in fields) for row in findings}

    baseline, current = keys(previous), keys(rows)
    require(len(baseline) == 13, 'Unexpected M7-D baseline')
    return dict(inherited=len(current & baseline), added=list(map(list, sorted(current - baseline))),
                removed=list(map(list, sorted(baseline - current))))


if __name__ == '__main__':
    summary = dict(status='incomplete', baseline='M7-D')
    try:
        image = summary['image'] = build('merchant')
        scan_service('merchant', image, summary)
        delta = summary['delta'] = compare_to_d(summary['high'])
        summary['runtime'] = smoke(image['id'])
        summary['status'] = 'passed'
        print('Merchant', image, summary['runtime'], summary['versions'], summary['merchant'])
        print('HIGH across all reports', len(summary['high']),
              'outside M7-D baseline', len(delta['added']))
    finally:
        (REPORTS / 'merchant-gate.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
