"""Reduce raw lab JSON without replacing missing observations with zeroes."""
import json
from pathlib import Path
import sys


def read(root, name):
    return json.loads((root / (name + '.json')).read_text(encoding='utf-8'))


def peak(rows, key):
    return max(r[key] for r in rows)


def capacity(trial):
    points = trial['timeline']
    db = [r['db'] for r in points]
    return dict(requested=peak(points, 'requested'), ready=peak(points, 'ready'),
                final_ready=points[-1]['ready'], max_connections=peak(db, 'connections'),
                max_active=peak(db, 'active'), max_lock_waits=peak(db, 'lock_waits'),
                all_clients_peak=peak(db, 'all_clients'), server_limit=db[-1]['max_connections'],
                observed_commits=db[-1]['trade_commits'] - db[0]['trade_commits'],
                observed_rollbacks=db[-1]['trade_rollbacks'] - db[0]['trade_rollbacks'],
                events=trial['events'])


def api(trial):
    results = {}
    for name, phase in trial['summary']['phases'].items():
        if phase['sent'] + phase['dropped'] != phase['planned'] or phase['ok'] + phase['errors'] != phase['sent']:
            raise ValueError('Request totals differ')
        results[name] = {key: phase[key] for key in ('planned', 'sent', 'dropped', 'ok', 'errors', 'throughput',
                                                     'p95_ms', 'p99_ms', 'pods')}
        results[name]['error_percent'] = round(100 * phase['errors'] / phase['sent'], 4)
    return dict(**capacity(trial), phases=results, startup=trial['pod_times'])


def kafka(trial):
    points = trial['timeline']
    latest = points[-1]['offsets']
    if not trial['producer']['end'] == latest['committed'] == latest['end']:
        raise ValueError('Uncommitted records')
    return dict(**capacity(trial), peak_sampled_lag=peak([r['offsets'] for r in points], 'total_lag'),
                duplicates_observed=trial['duplicates_seen'], max_recovery_age_s=peak(points, 'recovery_age_s'),
                partitions=latest, sent=trial['producer']['sent'],
                start_to_observed_catchup_ms=trial['caught_up_by_ms'] - trial['producer']['started_ms'])


def signal(run):
    panels = {name: len(rows) for name, rows in run['queries'].items()}
    missing = [p['title'] for group in run['queries'].values() for p in group if not p['samples']]
    return dict(panels=panels, no_data=missing, events=len(run['events']), traces=len(run['traces']),
                min_available_gib=run['min_available_gib'], timeline=run.get('timeline'),
                alerts=run.get('alerts', run.get('control_alerts')))


def summarize(root):
    suite = read(root, 'suite')
    if set(suite['runs']) != {'recovery', 'baseline', 'fault', 'observe', 'keda', 'hpa'} or not all(
            r['passed'] and r['removed'] for r in suite['runs'].values()):
        raise ValueError('Incomplete clean installs')
    if set(suite['processes']) != {'workers', 'due', 'takeover', 'early'} or not all(
            r['passed'] for r in suite['processes'].values()):
        raise ValueError('Incomplete process regression')
    report = dict(revision=suite['revision'], images=suite['images'])
    for name in ('baseline', 'observe', 'fault', 'hpa', 'keda'):
        case = read(root, name)
        if case['revision'] != suite['revision']:
            raise ValueError('Mixed revisions')
        if name == 'baseline':
            report[name] = case['calls']
        elif name in ('observe', 'fault'):
            report[name] = signal(case)
        else:
            reduce = api if name == 'hpa' else kafka
            report[name] = {mode: reduce(case[mode]) for mode in ('fixed', 'elastic')}
    return report


if __name__ == '__main__':
    directory = Path(sys.argv[1])
    payload = json.dumps(summarize(directory), indent=2, ensure_ascii=False, allow_nan=False)
    print(payload)
    (directory / 'summary.json').write_text(payload + '\n', encoding='utf-8')
