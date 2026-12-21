"""Run original Flyway resources in an isolated Job per application."""
import base64
import json
import os
import re
from pathlib import Path
import sys
import tempfile

from identity import LOCKED, PG, PG_HOST, RUNTIME_ROLES, obj
from lab import (APPS, INFRA, SERVICES, ROOT, apply, get, k, load_images, local_docker,
                 owned, require, run, single_node, wait_for)

REV = os.environ.get('NM_REVISION', '')
OBSOLETE = 'ec07a141fab9768119586901809029402bd7f6d8'
CORE = 'org/flywaydb/flyway-core/12.4.0/flyway-core-12.4.0.jar'


def require_revision():
    require(re.fullmatch('[0-9a-f]{40}', REV) and REV != OBSOLETE,
            'Set NM_REVISION explicitly to a current 40-character lowercase commit')


def image(service):
    require_revision()
    require(service in SERVICES, 'Unknown application image')
    return f'nexamall/{service}:{REV}'


def verify_images(*, nodes=False):
    """Cross-check build evidence before importing tags or running a migration hook."""
    require_revision()
    require(REV == run('git', '-C', str(ROOT), 'rev-parse', 'HEAD'), 'NM_REVISION differs from HEAD')
    local_docker()
    expected = {}
    for service in SERVICES:
        ref = image(service)
        path = ROOT / 'target/images' / (service + '.json')
        require(path.is_file(), f'Missing {path}, run scripts/build_images.py')
        build = json.loads(path.read_text(encoding='utf-8'))
        digest = build.get('id')
        require(build.get('revision') == REV and build.get('name') == ref and
                build.get('dirty') is False and re.fullmatch('sha256:[0-9a-f]{64}', digest or ''),
                f'Invalid or stale build evidence for {ref}')
        info, = json.loads(run('docker', 'image', 'inspect', ref))
        cfg = info.get('Config') or {}
        labels = cfg.get('Labels') or {}
        require(labels.get('org.opencontainers.image.revision') == REV and
                labels.get('org.opencontainers.image.title') == service + '-service' and
                cfg.get('User') == '10001:10001' and info.get('Id') == digest and
                ref in (info.get('RepoTags') or []), f'Image provenance mismatch for {ref}')
        expected['docker.io/' + ref] = digest
    if nodes:
        targets = [node for node in owned() if single_node() or not node.endswith('-control-plane')]
        require(targets, 'Missing application nodes')
        for node in targets:
            records = json.loads(run('docker', 'exec', node, 'crictl', 'images', '-o', 'json'))
            images = {tag: entry['id'] for entry in records['images'] for tag in entry.get('repoTags') or []}
            for ref, digest in expected.items():
                require(images.get(ref) == digest, f'Image ID mismatch on {node}: {ref}')
    return expected


def load():
    for ref, digest in verify_images().items():
        print(ref, digest)
    load_images(*map(image, SERVICES))
    verify_images(nodes=True)


def runner():
    with tempfile.TemporaryDirectory() as tmp:
        run('javac', '--release', '25', '-cp', str(Path.home() / '.m2/repository' / CORE),
            '-d', tmp, str(ROOT / 'deploy/kind/Migrate.java'))
        code = base64.b64encode((Path(tmp) / 'Migrate.class').read_bytes()).decode()
    apply(obj('ConfigMap', 'flyway-runner', APPS, binaryData={'Migrate.class': code}))


def job(name, account, container, volumes, uid=10001, fail=False, observer=None):
    labels = dict(app=account)
    pod = dict(serviceAccountName=account, automountServiceAccountToken=False,
               securityContext=dict(runAsUser=uid, runAsGroup=uid, fsGroup=uid),
               restartPolicy='Never', containers=[container], volumes=volumes)
    manifest = dict(apiVersion='batch/v1', kind='Job',
                    metadata=dict(generateName=name + '-', namespace=APPS),
                    spec=dict(backoffLimit=0, activeDeadlineSeconds=150,
                              template=dict(metadata=dict(labels=labels), spec=pod)))
    ref = k('create', '-f', '-', '-o', 'name', data=json.dumps(manifest))
    print(ref)
    def finished():
        return any(c['status'] == 'True' and c['type'] in ('Complete', 'Failed')
                   for c in get(ref).get('status', {}).get('conditions', []))
    wait_for(finished, ref + ' timed out', 180)
    status = get(ref)['status']
    require(bool(status.get('succeeded')) != fail, ref + ' unexpected exit, inspect pod events')
    if observer:
        observer(get('pods', APPS, '-l', 'job-name=' + ref.split('/')[1])['items'][0])
    return k('-n', APPS, 'logs', ref, private=True)


def db_env(service, role):
    return [dict(name='DB_' + field.upper(), valueFrom=dict(secretKeyRef=dict(
        name=service + '-' + role, key='username' if field == 'user' else field)))
        for field in ('user', 'password')]


def migrate(service, fail=False, *, verified=None):
    ref = verified.ref(service) if verified else image(service)
    volumes = [dict(name='runner', configMap=dict(name='flyway-runner')), dict(name='tmp', emptyDir={})]
    mounts = [dict(name='runner', mountPath='/runner', readOnly=True), dict(name='tmp', mountPath='/tmp')]
    if fail:
        apply(obj('ConfigMap', 'broken', APPS, data={'V999__broken.sql': 'SELECT 1 / 0;'}))
        volumes.append(dict(name='broken', configMap=dict(name='broken')))
        mounts.append(dict(name='broken', mountPath='/broken', readOnly=True))
    container = dict(name='flyway', image=ref, imagePullPolicy='Never',
                     command=['java', '-cp', '/runner:/app.jar:/app/lib/*', 'Migrate', service] + (['test'] if fail else []),
                     securityContext=LOCKED, volumeMounts=mounts, env=db_env(service, 'migrate'),
                     envFrom=[dict(configMapRef=dict(name=service))])
    out = job('flyway-' + service, service + '-migrate', container, volumes, fail=fail,
              observer=(lambda pod: verified.observe(service, pod)) if verified else None)
    if fail:
        require('division by zero' in out, 'Expected injected SQL error')
        k('-n', APPS, 'delete', 'configmap/broken')
        print('Rejected V999 as expected')
    else:
        require(service + ' applied=' in out, 'Missing migration result')
        print(out.splitlines()[-1])


def sql(service, statement):
    return k('-n', INFRA, 'exec', '-i', 'postgres-0', '--', 'psql', '-XqAt', '-U', 'postgres',
             '-d', service, '-v', 'ON_ERROR_STOP=1', data=statement)


def history(service):
    return sql(service, """select installed_rank,version,checksum,success from public.flyway_schema_history
                            order by installed_rank;""")


def runtime_probes(account):
    if account == 'trade-api':
        return ("""SELECT id FROM trade.purchase WHERE false FOR UPDATE;
                   UPDATE trade.line SET state=state WHERE false;
                   INSERT INTO trade.work (purchase_id,kind,due_at)
                       SELECT purchase_id,'DUE',expires_at FROM trade.outbox WHERE false;""",
                ['SELECT * FROM trade.' + name for name in
                 ('inbox', 'payment_inbox', 'notice', 'isolated', 'work', 'payment_review')] +
                ['UPDATE trade.work SET generation=1 WHERE false',
                 'UPDATE trade.purchase SET recovery_generation=1 WHERE false'])
    if account == 'trade-worker':
        return ("""SELECT * FROM trade.work WHERE false FOR UPDATE SKIP LOCKED;
                   UPDATE trade.purchase SET recovery_generation=recovery_generation+1 WHERE false;
                   INSERT INTO trade.payment_inbox SELECT * FROM trade.payment_inbox WHERE false;""",
                ['INSERT INTO trade.purchase SELECT * FROM trade.purchase WHERE false',
                 'UPDATE trade.payment_inbox SET payload=NULL WHERE false'])
    require(account == 'payment-worker', 'Unexpected runtime role')
    return ("""SELECT * FROM payment.outbox WHERE false FOR UPDATE SKIP LOCKED;
               UPDATE payment.outbox SET generation=generation+1,lease_until=NULL,sent_at=NULL WHERE false;""",
            ['SELECT * FROM payment.orders', 'SELECT * FROM payment.refunds',
             'INSERT INTO payment.outbox SELECT * FROM payment.outbox WHERE false',
             'UPDATE payment.outbox SET amount=0 WHERE false'])


def rights(service, role='app'):
    table = {'trade': 'trade.purchase', 'inventory': 'public.inventory',
             'payment': 'payment.orders', 'channel': 'channel.payment_attempt'}[service]
    insert = {
        'inventory': 'VALUES (99999991, 99999991, 1, 0)',
        'trade': "(id,buyer_id,submit_key,request,currency,total,phase) VALUES "
                 "(gen_random_uuid(),1,'lab-probe','probe','JPY',1,'PREPARING')",
        'payment': "(purchase_id,buyer_id,amount,currency,expires_ms,snapshot) VALUES "
                   "('lab-probe',1,1,'JPY',1,'probe')",
        'channel': "VALUES ('lab-probe','lab-probe',1,'JPY','PENDING')"
    }[service]
    account = f'{service}-{role}'
    allowed = f'insert into {table} {insert}; select count(*) from {table};'
    denied = ['create table public.forbidden(i int)', f'alter table {table} add column forbidden int',
              'select * from public.flyway_schema_history']
    if role != 'app':
        allowed, extra = runtime_probes(account)
        denied.extend([f'create table {service}.forbidden(i int)',
                       f'delete from {service}.outbox where false', *extra])
    checks = ' '.join("'" + stmt + "'" for stmt in denied)
    other = next(x for x in SERVICES if x != service)
    script = f"""
export PGUSER="$DB_USER" PGPASSWORD="$DB_PASSWORD" PGHOST={PG_HOST} PGDATABASE={service}
query() {{ psql -XqwAt -v ON_ERROR_STOP=1 -c "$1"; }}
test "$(query 'select current_user')" = {service}_{role}
query "begin; {allowed} rollback;"
for stmt in {checks}; do
    if msg=$(query "BEGIN; $stmt; ROLLBACK" 2>&1); then exit 1; fi
    echo "$msg" | grep -Eq 'permission denied|must be owner'
done
if msg=$(PGDATABASE={other} query 'select 1' 2>&1); then exit 1; fi
echo "$msg" | grep -q 'permission denied for database'
echo permissions-ok
"""
    container = dict(name='rights', image=PG, imagePullPolicy='Never', securityContext=LOCKED,
                     command=['sh', '-ec', script], env=db_env(service, role))
    result = job('rights-' + account, account, container, [], uid=999)
    require('permissions-ok' in result, 'Role check failed')
    print(account, 'DML verified, CREATE/ALTER/history and cross-database denied', len(denied), 'negative probes')


def check():
    verify_images(nodes=True)
    runner()
    for service in SERVICES:
        migrate(service)
        before = history(service)
        count = len(list((ROOT / (service + '-service') / 'src/main/resources/db/migration').glob('V*.sql')))
        require(len(before.splitlines()) == count and all(row.endswith('|t') for row in before.splitlines()),
                'Migration history mismatch')
        if service == 'inventory':
            migrate(service, fail=True)
            require(history(service) == before, 'Failed SQL changed history')
        migrate(service)
        require(history(service) == before, 'Retry changed history')
        print(service, count, 'unchanged checksums and ranks')
        rights(service)
        for role in RUNTIME_ROLES.get(service, ()):
            rights(service, role)


if __name__ == '__main__':
    owned()
    {'load': load, 'runner': runner, 'check': check}[sys.argv[1]]()
