"""Start the lab PostgreSQL instance and reconcile roles before Flyway runs."""
import base64
import re
import secrets

from identity import LOCKED, PG, PG_HOST, obj, roles
from lab import APPS, INFRA, SERVICES, apply, get, k, owned, require, wait_for


def pod(account, container, volumes):
    return dict(metadata=dict(labels=dict(app=account)), spec=dict(
        serviceAccountName=account, automountServiceAccountToken=False,
        securityContext=dict(runAsUser=999, runAsGroup=999, fsGroup=999),
        containers=[container], volumes=volumes))


def admin_env(name):
    return dict(name=name, valueFrom=dict(secretKeyRef=dict(name='pg-admin', key='password')))


def postgres(node=None):
    labels = dict(app='postgres')
    service = obj('Service', 'postgres', INFRA, spec=dict(
        clusterIP='None', selector=labels, ports=[dict(name='postgres', port=5432)]))
    probe = {'exec': dict(command=['pg_isready', '-h', '127.0.0.1', '-U', 'postgres']),
             'periodSeconds': 5, 'timeoutSeconds': 3}
    container = dict(
        name='postgres', image=PG, imagePullPolicy='Never', securityContext=LOCKED,
        ports=[dict(name='postgres', containerPort=5432)],
        resources=dict(requests=dict(cpu='100m', memory='128Mi'),
                       limits=dict(cpu='1', memory='512Mi')),
        startupProbe=dict(probe, failureThreshold=36), readinessProbe=probe,
        env=[admin_env('POSTGRES_PASSWORD'), dict(name='PGDATA', value='/work/data'),
             dict(name='POSTGRES_INITDB_ARGS', value='--auth-host=scram-sha-256 --auth-local=trust')],
        volumeMounts=[dict(name='data', mountPath='/work'), dict(name='tmp', mountPath='/tmp'),
                      dict(name='run', mountPath='/var/run/postgresql')])
    claim = dict(metadata=dict(name='data'), spec=dict(
        storageClassName='standard', accessModes=['ReadWriteOnce'],
        resources=dict(requests=dict(storage='1Gi'))))
    template = pod('postgres', container, [dict(name=n, emptyDir={}) for n in ('run', 'tmp')])
    if node:
        template['spec']['nodeSelector'] = {'kubernetes.io/hostname': node}
    apply(service, obj('StatefulSet', 'postgres', INFRA, 'apps/v1', spec=dict(
        serviceName='postgres', replicas=1, selector=dict(matchLabels=labels),
        template=template, volumeClaimTemplates=[claim])))
    k('-n', INFRA, 'rollout', 'status', 'sts/postgres', '--timeout=210s')


# No passwords in Job arguments, SQL text, shell traces or psql output.
# psql's password command encrypts client-side. The Job runs without a tty.
INIT = r"""
sql() { psql -Xwq -v ON_ERROR_STOP=1 "$@"; }
sql -d postgres <<'SQL'
REVOKE ALL ON DATABASE postgres, template1 FROM PUBLIC;
SQL
for db in "$@"; do
    sql -d postgres <<SQL
SELECT 'CREATE DATABASE $db' WHERE NOT EXISTS
    (SELECT FROM pg_database WHERE datname = '$db') \gexec
REVOKE ALL ON DATABASE $db FROM PUBLIC;
SQL
    for file in /credentials/"${db}_"*; do
        role=${file##*/}
        sql -d postgres <<SQL
SELECT 'CREATE ROLE $role LOGIN' WHERE NOT EXISTS
    (SELECT FROM pg_roles WHERE rolname = '$role') \gexec
GRANT CONNECT ON DATABASE $db TO $role;
SQL
        pw=$(cat "$file")
        printf '%s\n%s\n' "$pw" "$pw" | sql -d postgres -c "\password $role" 2>/dev/null ||
            { echo "Password setup failed for $role" >&2; exit 1; }
        unset pw
    done
    sql -d "$db" <<SQL
GRANT CREATE ON DATABASE $db TO ${db}_migrate;
REVOKE ALL ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA public TO ${db}_app;
GRANT USAGE, CREATE ON SCHEMA public TO ${db}_migrate;
SQL
    echo "$db ready"
done
"""


def initialize():
    data = {}
    for db in SERVICES:
        for kind in roles(db):
            fields = get(f'secret/{db}-{kind}', APPS)['data']
            role = base64.b64decode(fields['username']).decode()
            require(role == f'{db}_{kind}', f'Unexpected username for {db}-{kind}')
            require(re.fullmatch(rb'[0-9a-f]{64}', base64.b64decode(fields['password'])),
                    f'Unexpected credential format for {db}-{kind}')
            require(fields['password'] not in data.values(), 'Database credential reuse')
            data[role] = fields['password']
    name = 'db-init-' + secrets.token_hex(6)
    container = dict(
        name='db-init', image=PG, imagePullPolicy='Never', securityContext=LOCKED,
        command=['sh', '-ec', INIT, 'db-init', *SERVICES],
        env=[admin_env('PGPASSWORD'), dict(name='PGUSER', value='postgres'),
             dict(name='PGHOST', value=PG_HOST), dict(name='PGCONNECT_TIMEOUT', value='10')],
        volumeMounts=[dict(name='credentials', mountPath='/credentials', readOnly=True)])
    template = pod('db-init', container, [dict(name='credentials', secret=dict(
        secretName=name, defaultMode=0o440))])
    template['spec']['restartPolicy'] = 'Never'
    job = obj('Job', name, INFRA, 'batch/v1', spec=dict(
        template=template, backoffLimit=0, activeDeadlineSeconds=100))

    def completed():
        status = get('job/' + name, INFRA).get('status', {})
        require(not status.get('failed'), f'{name} failed during database initialization')
        return status.get('succeeded') == 1

    try:
        apply(obj('Secret', name, INFRA, immutable=True, data=data), private=True)
        apply(job)
        wait_for(completed, 'Database initialization timed out')
        print('Initialized databases and roles:', *SERVICES)
    finally:
        k('-n', INFRA, 'delete', 'job/' + name, 'secret/' + name,
          '--ignore-not-found', '--cascade=foreground', '--timeout=60s')


if __name__ == '__main__':
    owned()
    postgres()
    initialize()
