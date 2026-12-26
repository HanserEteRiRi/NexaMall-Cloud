"""Run merchant migrations and serving mode against disposable loopback-only Postgres."""
from contextlib import ExitStack
import json
import os
import secrets
import time

from gateway_smoke import credentials, docker
from identity_image import container, wait_for
from scan import require


def smoke(image_id):
    public, archive = credentials('merchant')
    with ExitStack() as stack:
        db = container('none', 'postgres:17.12', dict(POSTGRES_PASSWORD=secrets.token_hex(24),
                                                      POSTGRES_INITDB_ARGS='--auth-host=scram-sha-256'),
                       '-d', '--tmpfs', '/var/lib/postgresql/data')
        stack.callback(docker, 'rm', '-fv', db)
        wait_for(db, 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres')
        owner, app = secrets.token_hex(24), secrets.token_hex(24)
        psql = ['exec', '-i', db, 'psql', '-XqAt', '-U', 'postgres', '-v', 'ON_ERROR_STOP=1']
        docker(*psql, input=f"""
            CREATE ROLE merchant_migrate LOGIN PASSWORD '{owner}';
            CREATE ROLE merchant_app LOGIN PASSWORD '{app}';
            CREATE DATABASE merchant OWNER merchant_migrate;
            REVOKE ALL ON DATABASE postgres, template1, template0, merchant FROM PUBLIC;
            GRANT CONNECT ON DATABASE merchant TO merchant_app, merchant_migrate;
        """.encode())
        network = 'container:' + db

        def create(mode, username, password, **env):
            env.update(MERCHANT_MODE=mode, SPRING_DATASOURCE_USERNAME=username,
                       SPRING_DATASOURCE_PASSWORD=password,
                       SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/merchant')
            flags = [arg for key in env for arg in ('-e', key)]
            cid = docker('create', '--pull=never', '--network', network, *flags, image_id,
                         env=dict(os.environ, **env))
            stack.callback(docker, 'rm', '-fv', cid)
            return cid

        migration = create('migrate', 'merchant_migrate', owner)
        docker('start', migration)
        require(docker('wait', migration) == '0', 'Merchant migration failed')
        versions = docker(*psql, '-d', 'merchant', '-c',
                          'SELECT version FROM public.flyway_schema_history WHERE success ORDER BY installed_rank')
        require(versions.splitlines() == [str(i) for i in range(1, 12)], 'Unexpected merchant migrations')

        cid = create('serve', 'merchant_app', app, MERCHANT_PORT='18083', NM_MERCHANT_GRPC_PORT='18084',
                     NM_TLS_DIR='/merchant-tls', IDENTITY_PUBLIC_KEY=public)
        docker('cp', '-a', '-', cid + ':/', input=archive)
        docker('start', cid)
        # The listener starts before main checks the restricted role and category query.
        for _ in range(60):
            if 'merchant-ready categories=3' in docker('logs', cid):
                break
            require(docker('inspect', '-f', '{{.State.Running}}', cid) == 'true', 'Merchant exited early')
            time.sleep(1)
        else:
            raise TimeoutError('Merchant database readiness failed')
        wait_for(cid, 'bash', '-ec', 'test "$(stat -c %u:%a /merchant-tls/key.pem)" = 10001:400\n'
                 'exec 3<>/dev/tcp/127.0.0.1/$MERCHANT_PORT')
        runtime = json.loads(docker('inspect', cid))[0]
        processes = docker('top', cid, '-eo', 'pid,uid,comm').splitlines()
        state = runtime['State']
        require(runtime['Image'] == image_id and runtime['Mounts'] == [] and state['Running']
                and runtime['HostConfig']['NetworkMode'] == network and runtime['Config']['User'] == '10001:10001'
                and [str(state['Pid']), '10001', 'java'] in [line.split() for line in processes],
                'Unexpected merchant runtime')
        return dict(uid=10001, pid1='java', mounts=[], migrations=len(versions.splitlines()),
                    network='shared-loopback', port=18083, categories=3)
