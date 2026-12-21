"""Offline audit of downloaded, unmodified Signed delivery artifacts."""
import json
import os
from pathlib import Path
import sys

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import delivery_gate
import expand
import interruption
import oci
import outage
import rollout
import sampling
import settlement
from lab import SERVICES, require


def gates(directory, evidence):
    result = {}
    for rev in (oci.BASE, evidence['revision']):
        stage = evidence['stages'][rev]
        root = directory / rev
        payload = (root / 'approved.json').read_bytes()
        approved = json.loads(payload)
        require(oci.digest(payload) == stage['approved'], 'Approved bytes changed')
        delivery_gate.verify(approved, rev, root)
        require({'service', 'commit', 'approved', 'wrongKey', 'unsigned', 'digest'} <= stage['negative'].keys(),
                'Missing signature rejection controls')
        for name in SERVICES:
            source = approved['origins'][name]
            sig = stage['signatures'][name]
            require(sig['approved'] == stage['approved'] and sig['commit'] == rev and sig['service'] == name
                    and sig['ref'] == source['ref'] and sig['ref'].endswith('@' + source['manifest']) and
                    evidence['trust'].items() <= sig.items(), 'Signature record mismatch')
            require(any(row['ref'] == source['ref'] for row in stage['pods']), 'No workload evidence')
            for item in stage['pods'] + stage['nodes']:
                if item['ref'] == source['ref']:
                    require(item['config'] == source['config'], 'Unexpected CRI config')
        allowed = {source['ref'] for source in approved['origins'].values()}
        require(all(item['ref'] in allowed for kind in ['nodes', 'pods', 'deployments']
                    for item in stage[kind]), 'Mixed digest')
        result[rev] = dict(tests=approved['tests'], high=approved['fixable_high'], origins=approved['origins'],
                           approval=stage['approved'], pods=len(stage['pods']), nodes=len(stage['nodes']))
    return result


def ledger(order, index, count):
    totals = settlement.audit(order['records'], count, index)
    require(order['totals'] == totals and totals['net'] == 12000*index and not totals['pending'],
            'Ledger mismatch')
    require(set(order['offsets']) == set(settlement.GROUPS), 'Missing consumer group')
    for group, row in order['offsets'].items():
        topic, events = settlement.GROUPS[group]
        require(row['topic'] == topic and len(row['end']) == 3 and row['end'] == row['committed'] and
                sum(row['end']) == events*index + row['extra'] and row['extra'] >= 0, 'Offset mismatch')
    return totals


def measure(monitor):
    summary = sampling.summarize(monitor['samples'])
    peaks = sampling.peaks(monitor['queues'])
    require(summary == monitor['summary'] and peaks == monitor['queue_peaks'] and
            not monitor['aborted'] and summary['ok'], 'Inconsistent samples')
    return dict(requests=summary, backlog=peaks)


def case(number, row):
    result = measure(row['monitor'])
    if number in interruption.POINTS:
        timeline = row['timeline']
        interruption.validate(timeline)
        interruption.same_lines(row['intermediate'], row['order'])
        result['lease_ms'] = [timeline[k] for k in ('remaining_at_observation_ms', 'expired_to_claim_ms',
                                                   'claim_to_finish_ms')]
        result['exit_error_ms'] = timeline['kill_uncertainty_ms']
        at = timeline['killed_by_ms']
        recovered = timeline['finished_ms']
        if number == 7:
            require('lag_zero_ms' in timeline and all(
                r['end'] == r['committed'] for r in row['offsets_while_pending'].values()), 'No lag evidence')
    elif number == 3:
        outage.check(row)
        t = row['timeline']
        at, recovered = t['scale_down_ms'], t['duplicate_by_ms']
        result.update(broker_ms=t['broker_ready_by_ms']-at, same_event=row['sent']['event_id'])
    elif number in (4, 5):
        t = row['timeline']
        at, recovered = t['inject_ms'], t['balanced_ms']
        result.update(survivor_ms=t['survivor_success_ms']-at, endpoints_ms=t['two_endpoints_ms']-at,
                      scheduled_ms=t['scheduled_ms']-at)
        if number == 5:
            require(row['node_before']['ready'] == 'True' and
                    row['node_before']['uid'] == row['node_after']['uid'] and row['node_after']['ready'] == 'True'
                    and row['before'][row['victim']]['node'] != row['scheduled']['node']
                    and t['stopped_ms'] < t['node_unready_ms'] < t['restart_ms'], 'No cross-node recovery')
    else:
        at, recovered = row['started_ms'], row['finished_ms']
        result['pay'] = sampling.summarize(row['payment'])
        require(result['pay'] == row['summary'] and row['overlap'], 'Missing pay overlap')
    result.update(recovery_ms=recovered-at, verified_ms=row['order']['times']['verified_by_ms']-at)
    return result


def report(directory):
    e = json.loads((directory / 'delivery.json').read_bytes())
    require(e['passed'] and e['base'] == oci.BASE and e['cleanup'] == dict(keys=True, registry=True, lab=True)
            and all(e[k]['removed'] for k in ('single', 'multi')), 'Incomplete experiment')
    versions = gates(directory, e)
    upgrade = e['single']['upgrade']
    expand.verify_history(upgrade['migration']['before'], upgrade['migration']['expanded'])
    rollback = upgrade['rollback']
    previous = versions[oci.BASE]['origins']['payment']['ref']
    rollout.assert_rollback(rollback['before'], rollback['after'], [r['status'] for r in rollback['history']],
                            previous, next(p['ref'] for p in rollback['snapshot']['pods'] if p['ready']))
    cases = {int(k): v for cluster in ('single', 'multi') for k, v in e[cluster]['cases'].items()}
    cases[6] = rollback
    require(set(cases) == set(range(1, 8)), 'Incomplete fault matrix')
    single = [upgrade['old'], rollback['order'], upgrade['newOnOld'], upgrade['normal']['order'],
              *(cases[i]['order'] for i in (1, 2, 7, 3, 4))]
    multi = [e['multi']['normal'], cases[5]['order']]
    totals = {name: [ledger(order, i, len(orders)) for i, order in enumerate(orders, 1)][-1]
              for name, orders in [('single', single), ('multi', multi)]}
    return dict(versions=versions, cases={n: case(n, cases[n]) for n in sorted(cases)},
                normal=measure(upgrade['normal']['monitor']), totals=totals, cleanup=e['cleanup'])


if __name__ == '__main__':
    print(json.dumps(report(Path(sys.argv[1])), indent=2))
