"""E.5 real SIGKILL at owned, post-commit checkpoints. The observer never advances work."""
from contextlib import ExitStack
import json
import re

import lab
from lab import APPS, get, k, owned, require, wait_for
from migrate import sql
import settlement
from takeover import CLOCK, logs, workers

POINTS = {1: 'confirmed', 2: 'recovery-claimed', 7: 'restocked'}


def clock():
    return int(sql('trade', 'SELECT ' + CLOCK))


def check_intermediate(case, lines, reservations, refund, restock):
    """Compare the same reservation IDs across services before fencing the old owner."""
    expected = [[1, 87, 1], [1, 88, 2], [2, 87, 1]]
    require([row[1:4] for row in lines] == expected and len({r[0] for r in lines}) == 3,
            'Wrong purchase lines')
    require(all(r[4] == ('CONFIRMED' if case == 7 else 'CONFIRMING') for r in lines),
            'Unexpected trade confirmation')
    confirmed = {1: 1, 2: 0, 7: 3}[case]
    require(reservations == [[*row[:4], 'CONFIRMED' if i < confirmed else 'RESERVED']
                             for i, row in enumerate(lines)], 'Unexpected inventory confirmation')
    if case == 7:
        require(len(refund) == 1 and refund[0][1:] == [lines[2][0], 1, 'PENDING'] and
                restock == [refund[0][:3]], 'Expected one committed B restock awaiting trade writeback')
    else:
        require(not refund and not restock, 'Premature refund')


def intermediate(case, o):
    def rows(service, statement):
        return [json.loads(r) for r in sql(service, statement).splitlines()]

    lines = rows('trade', f"""SELECT json_build_array(reservation_id,shop_id,sku_id,quantity,state)
        FROM trade.line WHERE purchase_id='{o.purchase}' ORDER BY shop_id,sku_id""")
    ids = ','.join("'" + r[0] + "'" for r in lines)
    reservations = rows('inventory', f"""SELECT json_build_array(reservation_id,shop_id,sku_id,quantity,status)
        FROM inventory_reservation WHERE reservation_id IN ({ids}) ORDER BY shop_id,sku_id""")
    refund = rows('trade', f"""SELECT json_build_array(d.refund_line_id,d.reservation_id,d.quantity,d.state)
        FROM trade.refund r JOIN trade.refund_line d USING(refund_id) WHERE r.purchase_id='{o.purchase}'""")
    restock = rows('inventory', f"""SELECT json_build_array(refund_line_id,reservation_id,quantity)
        FROM inventory_restock WHERE reservation_id IN ({ids})""")
    check_intermediate(case, lines, reservations, refund, restock)
    return dict(lines=lines, reservations=reservations, refund=refund, restock=restock)


def paused(o, active, point):
    row = sql('trade', f"""SELECT recovery_owner,recovery_generation,floor(extract(epoch FROM recovery_until)*1000)
        FROM trade.purchase WHERE id='{o.purchase}' AND phase='PAID' AND recovery_until>clock_timestamp()""")
    if not row:
        return None
    owner, generation, expires = row.split('|')
    victim, = [name for name in active if owner.startswith(name + '-')]
    text = logs(victim)
    claim = f'recovery-claim owner={owner} lease=Lease[id={o.purchase}, generation={generation}] claimed_ms='
    _, found, after = text.rpartition(claim)
    if found and 'local-checkpoint=' + point in after:
        return dict(owner=owner, generation=int(generation), expires_ms=int(expires), victim=victim,
                    original_claim_ms=int(after.split()[0]))
    return None


def kill(active, t):
    victim = t['victim']
    pod = get('pod/' + victim)
    node = pod['spec']['nodeName']
    uid = pod['metadata']['uid']
    status, = pod['status']['containerStatuses']
    target = status['containerID'].removeprefix('containerd://')
    require(node in owned() and uid == active[victim]['metadata']['uid'] and status['ready'] and
            status['containerID'] == active[victim]['status']['containerStatuses'][0]['containerID'] and
            re.fullmatch('[0-9a-f]{64}', target), 'Stale or unowned worker')
    t.update(node=node, victim_uid=uid, container=target, kill_start_ms=clock())
    require(t['kill_start_ms'] < t['expires_ms'], 'Lease expired before SIGKILL')
    lab.run('docker', 'exec', node, 'ctr', '-n', 'k8s.io', 'tasks', 'kill', '--signal', 'SIGKILL', target)

    def exited():
        state = json.loads(lab.run('docker', 'exec', node, 'crictl', 'inspect', target))['status']
        return state['state'] == 'CONTAINER_EXITED' and state['exitCode'] == 137

    wait_for(exited, 'Missing runtime exit 137', 10)
    t.update(killed_by_ms=clock(), exit_code=137)
    require(t['killed_by_ms'] < t['expires_ms'], 'Missed lease window')
    # The process is already dead. Retire its Pod so a restarted container cannot compete.
    k('-n', APPS, 'delete', 'pod/' + victim, '--wait=false')


def validate(t):
    require(t['exit_code'] == 137 and t['owner'] != t['successor'] and
            t['new_generation'] == t['generation'] + 1 and t['victim_uid'] != t['successor_uid'],
            'Expected a new owner in the next generation')
    require(t['original_claim_ms'] <= t['intermediate_by_ms'] <= t['kill_start_ms'] <=
            t['killed_by_ms'] <= t.get('lag_zero_ms', t['killed_by_ms']) < t['expires_ms'] <=
            t['claimed_ms'] <= t['finished_ms'], 'Invalid takeover timeline')
    require(t['observed_kill_to_finish_ms'] == t['finished_ms'] - t['killed_by_ms'] and
            t['remaining_at_observation_ms'] == t['expires_ms'] - t['killed_by_ms'] and
            t['expired_to_claim_ms'] == t['claimed_ms'] - t['expires_ms'] and
            t['claim_to_finish_ms'] == t['finished_ms'] - t['claimed_ms'], 'Incorrect lease decomposition')


def same_lines(before, order):
    after = sorted([r[5], *r[1:4]] for r in order['records']['trade']['line'] if r[0] == order['purchase'])
    require(after == sorted(r[:4] for r in before['lines']), 'Reservation identity changed during recovery')
    if before['restock']:
        require(before['restock'][0] in order['records']['inventory']['inventory_restock'],
                'Restock identity changed during recovery')


def observe(o, active, t):
    wait_for(lambda: sql('trade', f"""SELECT recovery_owner IS NULL AND recovery_until IS NULL
        AND recovery_failures=0 FROM trade.purchase WHERE id='{o.purchase}'""") == 't', 'Lease not cleared')
    generation, finished = map(int, sql('trade', f"""SELECT recovery_generation,
        floor(extract(epoch FROM recovery_after)*1000) FROM trade.purchase WHERE id='{o.purchase}'""").split('|'))
    wait_for(lambda: len(workers()) == 2 and t['victim'] not in workers(), 'Worker replacement missing', 150)
    current = workers()
    replacement, = set(current) - set(active)
    t.update(replacement=replacement, replacement_uid=current[replacement]['metadata']['uid'],
             replacement_ready_by_ms=clock())
    claims = []
    for name, pod in current.items():
        text = logs(name)
        lease = f'Lease[id={o.purchase}, generation={generation}]'
        pattern = rf'recovery-claim owner=(\S+) lease={re.escape(lease)} claimed_ms=(\d+)'
        for owner, start in re.findall(pattern, text):
            require(owner.startswith(name + '-') and
                    f'recovery-finish owner={owner} lease={lease} done=true applied=1' in text,
                    'Missing fenced completion')
            claims.append((name, pod['metadata']['uid'], owner, int(start)))
    require(len(claims) == 1, 'Expected exactly one successful claimant')
    name, uid, owner, claimed = claims[0]
    t.update(successor=owner, successor_pod=name, successor_uid=uid, new_generation=generation,
             claimed_ms=claimed, finished_ms=finished, kill_uncertainty_ms=t['killed_by_ms'] - t['kill_start_ms'],
             remaining_at_observation_ms=t['expires_ms'] - t['killed_by_ms'],
             expired_to_claim_ms=claimed - t['expires_ms'], claim_to_finish_ms=finished - claimed,
             observed_kill_to_finish_ms=finished - t['killed_by_ms'])
    validate(t)


def run(case: int, o: settlement.Order):
    point = POINTS[case]
    owned()
    active = workers()
    require(len(active) == 2 and all('--trade.pause=armed-delivery' in
            pod['spec']['containers'][0]['args'] for pod in active.values()), 'Expected two lab workers')
    o.submit()
    o.submit()
    o.pay()
    if case == 7:
        o.paid()
        o.notify()
        o.confirmed()
        o.refund()
    wait_for(lambda: sql('trade', f"SELECT recovery_owner IS NULL FROM trade.purchase WHERE id='{o.purchase}'")
             == 't', 'Previous lease outstanding')
    marker = '/tmp/nm-pause-' + point
    report = dict(checkpoint=point)
    with ExitStack() as cleanup:
        for name in active:
            k('-n', APPS, 'exec', name, '--', 'touch', marker)
            cleanup.callback(k, '-n', APPS, 'exec', name, '--', 'rm', '-f', marker)
        if case == 7:
            o.refunded()
        else:
            o.paid()
            o.notify()
        wait_for(lambda: paused(o, active, point), 'Worker did not pause at ' + point)
        t = report['timeline'] = paused(o, active, point)
        require(t, 'Checkpoint disappeared')
        report['intermediate'] = intermediate(case, o)
        t['intermediate_by_ms'] = clock()
        # Disarm both files. The blocked process remains at the stdin checkpoint until killed.
    kill(active, t)
    if case == 7:
        report['offsets_while_pending'] = settlement.offsets(o.index)
        require(sql('trade', f"SELECT state FROM trade.refund_line WHERE refund_id='{o.refund_id}'") ==
                'PENDING', 'Expected a pending restock despite zero lag')
        t['lag_zero_ms'] = clock()
        o.settled()
    else:
        o.confirmed()
    observe(o, active, t)
    print('E.5', case, t, flush=True)
    if case != 7:
        o.refund()
        o.refunded()
        o.settled()
    report['order'] = o.verify()
    same_lines(report['intermediate'], report['order'])
    return report
