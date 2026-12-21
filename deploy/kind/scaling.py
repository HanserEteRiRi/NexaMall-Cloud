"""Observation only. The runner never writes desired replicas while a controller is active."""
from datetime import datetime
import json
import time

from lab import APPS, ROOT, get, headroom, require
from migrate import sql


def ms(timestamp):
    return int(datetime.fromisoformat(timestamp.replace('Z', '+00:00')).timestamp() * 1000)


def stamp():
    return time.time_ns() // 1000000


def database(account):
    require(account in ('trade_api', 'trade_worker'), 'Unexpected database role')
    data = sql('trade', f"""
        SELECT count(*) FILTER (WHERE usename='{account}'),
               count(*) FILTER (WHERE usename='{account}' AND state='active'),
               count(*) FILTER (WHERE usename='{account}' AND wait_event_type='Lock'),
               count(*), current_setting('max_connections'),
               (SELECT xact_commit FROM pg_stat_database WHERE datname=current_database()),
               (SELECT xact_rollback FROM pg_stat_database WHERE datname=current_database())
        FROM pg_stat_activity WHERE backend_type='client backend'
        """)
    return dict(zip(('connections', 'active', 'lock_waits', 'all_clients', 'max_connections',
                     'trade_commits', 'trade_rollbacks'), map(int, data.split('|')), strict=True))


def sample(deployment, selector, account):
    require(headroom() >= 5, 'Low memory during experiment')
    point = dict(at_ms=stamp(), db=database(account), pods={})
    spec = get('deploy/' + deployment)
    point.update(requested=spec['spec']['replicas'], actual=spec['status'].get('replicas', 0),
                 ready=spec['status'].get('readyReplicas', 0))
    for pod in get('pods', APPS, '-l', selector)['items']:
        meta, status = pod['metadata'], pod['status']
        ready = next((ms(c['lastTransitionTime']) for c in status.get('conditions', [])
                      if c['type'] == 'Ready' and c['status'] == 'True'), None)
        point['pods'][meta['name']] = dict(created_ms=ms(meta['creationTimestamp']), ready_ms=ready,
                                          terminating=bool(meta.get('deletionTimestamp')),
                                          restarts=sum(c['restartCount'] for c in status.get('containerStatuses', [])))
    for item in get('hpa')['items']:
        if item['spec']['scaleTargetRef']['name'] == deployment:
            status = item.get('status', {})
            point['controller'] = dict(name=item['metadata']['name'], desired=status.get('desiredReplicas'),
                                       current=status.get('currentReplicas'), metrics=status.get('currentMetrics', []))
    return point


def events(name):
    return [dict(at=e.get('lastTimestamp') or e.get('eventTime'), reason=e['reason'],
                 count=e.get('count', 1), message=e['message'][:350])
            for e in get('events')['items'] if e['involvedObject']['name'] == name
            and e['involvedObject']['kind'] == 'HorizontalPodAutoscaler']


def check(points, controlled, limit):
    require(points and all(1 <= p['requested'] <= 3 for p in points), 'Replica bounds')
    require(max(p['db']['connections'] for p in points) <= limit, 'Connection budget')
    if controlled:
        require(max(p['ready'] for p in points) > 1 and points[-1]['requested'] == points[-1]['ready'] == 1,
                'Expected automatic expansion and contraction')
        require(any(p.get('controller', {}).get('desired', 0) in (2, 3) for p in points), 'No controller expansion')
    else:
        require(all('controller' not in p and p['requested'] == p['ready'] == 1 for p in points),
                'Fixed group changed')


def save(name, report):
    path = ROOT / 'target/lab' / (name + '.json')
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(report, indent=2, allow_nan=False) + '\n', encoding='utf-8')
