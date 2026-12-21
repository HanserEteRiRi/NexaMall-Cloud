"""Bootstrap identities. Never place credential values in Helm input."""
import base64
import secrets
import subprocess
import sys

from lab import (APPS, CONFIG, INFRA, NAME, SERVICES, apply, get, k, owned, require,
                 load_images, wait_for)

PG = 'postgres:17.12'
PG_HOST = 'postgres.infra.svc.cluster.local'
BROKER = 'kafka.infra.svc.cluster.local:9092'
RUNTIME_ROLES = {'trade': ('api', 'worker'), 'payment': ('worker',)}


def roles(service):
    return ('app', 'migrate', *RUNTIME_ROLES.get(service, ()))


APP_CONFIG = {
    'inventory': {'INVENTORY_GRPC_MODE': 'container'},
    'trade': {'TRADE_INVENTORY_MODE': 'container', 'TRADE_PAYMENT_MODE': 'container',
              'TRADE_KAFKA': BROKER},
    'payment': {'PAYMENT_KAFKA': BROKER},
    'channel': {'CHANNEL_PAYMENT_HOST': 'payment'},
}
LOCKED = dict(allowPrivilegeEscalation=False, readOnlyRootFilesystem=True,
              capabilities=dict(drop=['ALL']), runAsNonRoot=True,
              seccompProfile=dict(type='RuntimeDefault'))


def obj(kind, name, ns, version='v1', **fields):
    return dict(apiVersion=version, kind=kind, metadata=dict(name=name, namespace=ns), **fields)


def account(name, ns):
    return obj('ServiceAccount', name, ns, automountServiceAccountToken=False)


def secret(name, ns, **fields):
    apply(obj('Secret', name, ns, data={
        key: base64.b64encode(value.encode()).decode() for key, value in fields.items()
    }), private=True)


def password(name, ns=APPS):
    return base64.b64decode(get('secret/' + name, ns)['data']['password']).decode()


def setup():
    from network import policies
    apply(*(dict(apiVersion='v1', kind='Namespace', metadata=dict(name=ns)) for ns in (APPS, INFRA)))
    apply(*policies())
    for ns in (APPS, INFRA):
        apply(account('default', ns), account('verify', ns))
    apply(*(account(n, INFRA) for n in ('db-init', 'postgres', 'kafka', 'topics')))
    if not k('-n', INFRA, 'get', 'secret/pg-admin', '--ignore-not-found', '-o', 'name'):
        secret('pg-admin', INFRA, password=secrets.token_hex(32))
    for service in SERVICES:
        data = dict(SPRING_DATASOURCE_URL=f'jdbc:postgresql://{PG_HOST}:5432/{service}',
                    SPRING_FLYWAY_ENABLED='false', **APP_CONFIG[service])
        if service != 'inventory':
            data['SPRING_PROFILES_ACTIVE'] = 'local'
        apply(obj('ConfigMap', service, APPS, data=data))
        for role in roles(service):
            name = f'{service}-{role}'
            apply(account(name, APPS))
            if not k('-n', APPS, 'get', 'secret/' + name, '--ignore-not-found', '-o', 'name'):
                secret(name, APPS, username=f'{service}_{role}', password=secrets.token_hex(32))
    api = 'rbac.authorization.k8s.io'
    apply(obj('Role', 'read-config', APPS, api + '/v1',
              rules=[dict(apiGroups=[''], resources=['configmaps'], resourceNames=SERVICES,
                          verbs=['get'])]),
          obj('RoleBinding', 'read-config', APPS, api + '/v1',
              subjects=[dict(kind='ServiceAccount', name='verify', namespace=APPS)],
              roleRef=dict(apiGroup=api, kind='Role', name='read-config')))


def permissions():
    verify = 'system:serviceaccount:mall:verify'
    k('--as', verify, '-n', APPS, 'get', 'configmap/inventory')
    for ns in (APPS, INFRA):
        for sa in get('serviceaccounts', ns)['items']:
            name = sa['metadata']['name']
            require(sa.get('automountServiceAccountToken') is False, 'Unexpected automount')
            subject = f'system:serviceaccount:{ns}:{name}'
            target_secret = 'pg-admin' if ns == INFRA else (name if name in {
                f'{service}-{role}' for service in SERVICES for role in roles(service)
            } else 'inventory-app')
            for target, args in [(ns, ['get', 'secrets', '-o', 'name']),
                                 (ns, ['get', 'secret/' + target_secret, '-o', 'name']),
                                 (INFRA if ns == APPS else APPS, ['get', 'pods']),
                                 (ns, ['create', 'job', 'denied', '--image=busybox:1.37.0',
                                       '--dry-run=server'])]:
                p = subprocess.run(['kubectl', '--kubeconfig', CONFIG, '--context', 'kind-' + NAME,
                                    '--as', subject, '--as-group', 'system:serviceaccounts',
                                    '--as-group', 'system:serviceaccounts:' + ns,
                                    '--as-group', 'system:authenticated', '-n', target, *args],
                                   capture_output=True, timeout=20)
                require(p.returncode and b'forbidden' in p.stderr.lower(), f'RBAC failure {subject} {args}')
            print(subject, 'denied secret get/list, cross-namespace pods and job creation')


def rotation():
    # Disposable server. No persistent data or access to pg-admin in the application namespace.
    name = 'rotation'
    role = 'inventory-app'
    old = password(role)
    new = secrets.token_hex(32)
    env = [dict(name='POSTGRES_PASSWORD', valueFrom=dict(secretKeyRef=dict(name='pg-admin',
                                                                            key='password'))),
           dict(name='POSTGRES_INITDB_ARGS', value='--auth-host=scram-sha-256 --auth-local=trust'),
           dict(name='PGDATA', value='/work/data')]
    spec = dict(automountServiceAccountToken=False, serviceAccountName='postgres',
                restartPolicy='Never', terminationGracePeriodSeconds=3,
                securityContext=dict(runAsUser=999, runAsGroup=999, fsGroup=999),
                volumes=[dict(name=n, emptyDir={}) for n in ('work', 'run', 'tmp')],
                containers=[dict(name=name, image=PG, env=env, securityContext=LOCKED,
                    volumeMounts=[dict(name=n, mountPath=p) for n, p in
                                  [('work', '/work'), ('run', '/var/run/postgresql'), ('tmp', '/tmp')]])])
    pod = obj('Pod', name, INFRA, spec=spec)
    pod['metadata']['labels'] = {'role': name}
    apply(obj('NetworkPolicy', name, INFRA, 'networking.k8s.io/v1',
              spec=dict(podSelector=dict(matchLabels=dict(role=name)), policyTypes=['Ingress'])))
    apply(pod)
    def execute(script, value=''):
        return k('-n', INFRA, 'exec', '-i', name, '--', 'sh', '-ec', script,
                 data=value + '\n', private=True)
    try:
        k('-n', INFRA, 'wait', 'pod/' + name, '--for=condition=Ready', '--timeout=120s')
        wait_for(lambda: execute('pg_isready -h 127.0.0.1 -U postgres >/dev/null && echo ready || true')
                 == 'ready', 'Postgres unavailable')
        def login(value):
            return execute('read -r PGPASSWORD; export PGPASSWORD; '
                           'psql -XwAt -U inventory_app -h 127.0.0.1 -d postgres -c "select current_user" '
                           '2>&1 || true', value)
        sql = 'psql -Xq -v ON_ERROR_STOP=1 -U postgres'
        execute(sql, f"CREATE ROLE inventory_app LOGIN PASSWORD '{old}';")
        require(login(old) == 'inventory_app', 'Initial login failed')
        execute(sql, f"ALTER ROLE inventory_app PASSWORD '{new}';")
        secret(role, APPS, username='inventory_app', password=new)
        require('password authentication failed' in login(old)
                and login(password(role)) == 'inventory_app', 'Rotation failed')
        logs = k('-n', INFRA, 'logs', name, private=True)
        require(all(x not in logs for x in (old, new, password('pg-admin', INFRA))), 'Log leak')
        print('Rotation: old accepted before, old rejected after, new accepted. Logs clean.')
    finally:
        k('-n', INFRA, 'delete', 'pod/' + name, 'networkpolicy/' + name)


if __name__ == '__main__':
    owned()
    if sys.argv[1] == 'setup':
        setup()
    elif sys.argv[1] == 'check':
        permissions()
    elif sys.argv[1] == 'rotate':
        require(not k('-n', INFRA, 'get', 'sts/postgres', '--ignore-not-found', '-oname'),
                'Rotation test must precede persistent DB initialization')
        load_images(PG)
        rotation()
    else:
        raise SystemExit('setup | check | rotate')
