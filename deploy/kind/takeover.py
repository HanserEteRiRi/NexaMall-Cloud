"""Resident recovery in the owned lab. After SIGKILL only observe and lift the test fault."""
from contextlib import nullcontext
import json
import re

from balance import upgrade
from lab import APPS, get, k, owned, preflight, require, run, wait_for
from migrate import REV, image, sql
from releases import command
from resident import client
from scenario import expect, verify

MARKER = '/tmp/nm-restock-pause'
CLOCK = 'floor(extract(epoch FROM clock_timestamp())*1000)'


def workers():
    return {p['metadata']['name']: p for p in get('pods', APPS, '-l', 'app=trade,role=worker')['items']
            if not p['metadata'].get('deletionTimestamp') and
            any(c.get('ready') for c in p['status'].get('containerStatuses', []))}


def logs(name):
    return k('-n', APPS, 'logs', name, private=True)


def audit_images():
    seen = set()
    for pod in get('pods', APPS)['items']:
        labels = pod['metadata']['labels']
        if labels.get('role') not in ('server', 'api', 'worker') or pod['metadata'].get('deletionTimestamp'):
            continue
        service = labels['app']
        ref = image(service)
        status, = pod['status']['containerStatuses']
        require(status['ready'] and pod['spec']['containers'][0]['image'] == ref, 'Unexpected image')
        digest = run('docker', 'image', 'inspect', '--format', '{{.Id}}', ref)
        node = pod['spec']['nodeName']
        require(node in owned(), 'Unexpected node')
        actual = json.loads(run('docker', 'exec', node, 'crictl', 'inspecti', ref))['status']['id']
        require(actual == digest, 'Image digest mismatch')
        print('C.7', pod['metadata']['name'], REV, actual, status['imageID'])
        seen.add((service, labels['role']))
    require(seen == {('payment', 'server'), ('payment', 'worker'), ('trade', 'api'), ('trade', 'worker'),
                     ('inventory', 'server'), ('channel', 'server')}, 'Missing deployed role')


def transact(post, outage=nullcontext):
    buyer = dict(buyer=7, key='resident')
    response = post('/submit', dict(**buyer, items='1:87:1,1:88:2,2:87:1'))
    purchase = sql('trade', 'SELECT id FROM trade.purchase')
    require(response == f'purchase={purchase} status=AWAITING_PAYMENT', response)
    require(post('/query', buyer) == response, 'Buyer query mismatch')
    response = post('/pay', {**buyer, 'payment-key': 'first'})
    attempt = sql('payment', 'SELECT attempt_id FROM payment.attempts')
    require(f'attempt={attempt} status=PENDING' in response, response)
    with outage():
        for action in ('paid', 'notify'):
            require('status=PAID' in command('channel', action, '--channel.attempt=' + attempt), 'Payment failed')
        wait_for(lambda: sql('trade', "SELECT count(*) FROM trade.shop_order WHERE fulfillment='READY'") == '2',
                 'Automatic confirmation failed')
        expect('inventory', 'SELECT available,reserved FROM inventory ORDER BY shop_id,sku_id', '9|0\n3|0\n1|0\n9|0')
    response = post('/refund', {**buyer, 'shop': 2, 'refund-key': 'return-2'})
    refund = sql('trade', 'SELECT refund_id FROM trade.refund')
    require(f'refund={refund} status=PENDING' in response, response)
    expect('payment', 'SELECT amount,refund_pending,refunded FROM payment.orders', '19500|7500|0')
    require('status=REFUNDED' in command('channel', 'refunded', '--channel.attempt=' + refund), 'Refund failed')
    print('C.7', purchase, attempt, refund, 'refund notice omitted')
    return purchase


def interrupt(active, evidence=None):
    wait_for(lambda: sql('inventory', 'SELECT count(*) FROM inventory_restock') == '1', 'No inventory restock')
    if evidence is not None:
        evidence['stock_visible_by_ms'] = int(sql('inventory', 'SELECT ' + CLOCK))
    line = sql('inventory', 'SELECT refund_line_id,reservation_id,quantity FROM inventory_restock')
    expect('trade', 'SELECT refund_line_id,reservation_id,quantity,state FROM trade.refund_line', line + '|PENDING')
    owner, generation, expires = sql('trade', """
        SELECT recovery_owner,recovery_generation,floor(extract(epoch FROM recovery_until)*1000)
        FROM trade.purchase WHERE recovery_until>clock_timestamp()
        """).split('|')
    victim, = [name for name in active if owner.startswith(name + '-')]
    standby, = set(active) - {victim}
    require('local-checkpoint=restocked' in logs(victim), 'Owner not at fault point')
    pod = get('pod/' + victim)
    node = pod['spec']['nodeName']
    require(node in owned() and pod['metadata']['uid'] == active[victim]['metadata']['uid'], 'Stale worker')
    status, = pod['status']['containerStatuses']
    target = status['containerID'].removeprefix('containerd://')
    require(re.fullmatch('[0-9a-f]{64}', target) and status['ready'], 'Unexpected runtime')
    # Remove only the surviving worker's injected pause. No RPC or database mutation.
    k('-n', APPS, 'exec', standby, '--', 'mv', MARKER, MARKER + '.disabled')
    before = int(sql('trade', 'SELECT ' + CLOCK))
    run('docker', 'exec', node, 'ctr', '-n', 'k8s.io', 'tasks', 'kill', '--signal', 'SIGKILL', target)
    def killed():
        state = json.loads(run('docker', 'exec', node, 'crictl', 'inspect', target))['status']
        return state['state'] == 'CONTAINER_EXITED' and state['exitCode'] == 137
    wait_for(killed, 'Expected SIGKILL', 10)
    killed_at = int(sql('trade', 'SELECT ' + CLOCK))
    require(killed_at < int(expires), 'Missed the lease window')
    print('C.7 killed', victim, target, 'exit=137 owner', owner, 'generation', generation,
          'stock committed', line, 'trade PENDING', 'kill_ms', before, killed_at, 'expires_ms', expires)
    if evidence is not None:
        evidence.update(stock_line=line, owner=owner, victim=victim, generation=int(generation),
                        kill_start_ms=before, killed_by_ms=killed_at, expires_ms=int(expires),
                        remaining_at_observation_ms=int(expires) - killed_at)
    # Remove only the crashed Pod. Its Deployment rebuilds it independently of the lease.
    k('-n', APPS, 'delete', 'pod/' + victim, '--wait=false')
    return owner, int(generation), int(expires), killed_at, victim


def observe(purchase, crash, original, evidence=None):
    owner, generation, expires, killed_at, victim = crash
    wait_for(lambda: sql('trade', 'SELECT state FROM trade.refund_line') == 'RESTOCKED', 'No automatic takeover')
    wait_for(lambda: sql('trade', 'SELECT recovery_owner IS NULL FROM trade.purchase') == 't', 'Lease not cleared')
    current, finished = map(int, sql('trade', """
        SELECT recovery_generation,floor(extract(epoch FROM recovery_after)*1000) FROM trade.purchase
        """).split('|'))
    require(current == generation + 1, 'Unexpected retry')
    wait_for(lambda: len(workers()) == 2 and victim not in workers(), 'Pod replacement missing')
    active = workers()
    require(len(set(active) & set(original)) == 1, 'Expected one replacement')
    proof = []
    for name in active:
        output = logs(name)
        pattern = rf'recovery-claim owner=(\S+) lease=Lease\[id={purchase}, generation={current}\] claimed_ms=(\d+)'
        for successor, start in re.findall(pattern, output):
            require(f'recovery-finish owner={successor} lease=Lease[id={purchase}, generation={current}] '
                    'done=true applied=1' in output, 'Missing lease completion')
            proof.append((name, successor, int(start)))
    require(len(proof) == 1, f'Expected exactly one successful claimant, observed {len(proof)}')
    name, successor, claimed = proof[0]
    require(owner != successor and expires <= claimed <= finished, 'Stale owner or premature claim')
    if evidence is not None:
        evidence.update(successor=successor, successor_pod=name, new_generation=current,
                        claimed_ms=claimed, finished_ms=finished, expired_to_claim_ms=claimed - expires,
                        claim_to_finish_ms=finished - claimed, observed_kill_to_finish_ms=finished - killed_at)
    print('C.7 successor', name, successor, 'generation', current, 'claimed_ms', claimed,
          'wait_after_kill_ms', claimed - killed_at, 'finished_ms', finished, 'total_ms', finished - killed_at,
          'rebuilt', sorted(set(active) - set(original)))
    verify()


def main():
    owned()
    preflight()
    require(REV == run('git', 'rev-parse', 'HEAD'), 'Rebuild the lab from the checked out revision')
    upgrade('trade', 'api.replicas=1', 'worker.replicas=2', 'worker.leaseSeconds=30', 'worker.pause=armed-restocked')
    k('-n', APPS, 'rollout', 'status', 'deploy/trade-worker', '--timeout=150s')
    audit_images()
    active = workers()
    require(len(active) == 2, 'Two live workers required')
    expect('trade', 'SELECT count(*) FROM trade.purchase', '0')
    expect('inventory', 'SELECT count(*) FROM inventory', '0')
    sql('inventory', 'INSERT INTO inventory VALUES (1,87,10,0),(1,88,5,0),(2,87,2,0),(3,87,9,0)')
    for name in active:
        k('-n', APPS, 'exec', name, '--', 'touch', MARKER)
    with client() as post:
        purchase = transact(post)
        crash = interrupt(active)
        observe(purchase, crash, active)


if __name__ == '__main__':
    main()
