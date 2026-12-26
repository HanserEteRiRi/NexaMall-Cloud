"""Verify the local identity image after Verify's original Java and four-image scans."""
from contextlib import ExitStack
from datetime import datetime, timezone
import json
import base64
import os
import re
import secrets
import subprocess
import time

from scan import REPORTS, ROOT, SERVICES, assess, bom, read, require, run, trivy

BASELINE = '0de940d2d62b644ef0b49c1529b6ff3b5df531d2'
DEPS = ('identity-service', 'spring-boot', 'spring-security-crypto',
        'spring-security-oauth2-authorization-server', 'java-otp', 'nimbus-jose-jwt')


GATEWAY_DEPS = ('gateway-service', 'spring-boot', 'spring-cloud-gateway-server-webflux',
                'spring-security-oauth2-resource-server', 'spring-webflux', 'nimbus-jose-jwt')


MERCHANT_DEPS = ('merchant-service', 'spring-boot', 'mybatis-plus-core', 'postgresql', 'flyway-core',
                 'grpc-core', 'spring-security-oauth2-jose')
STANDALONE = {'identity': DEPS, 'gateway': GATEWAY_DEPS, 'merchant': MERCHANT_DEPS}


def build(service='identity'):
    require(service in STANDALONE, 'Unexpected standalone service')
    revision = run('git', 'rev-parse', 'HEAD')
    require(not run('git', 'status', '--porcelain'), 'Build from a clean checkout')
    bases = [line.split()[1] for line in (ROOT / 'Dockerfile').read_text().splitlines()
             if line.startswith('FROM ')]
    require(len(bases) == 2 and all(re.fullmatch(r'.+@sha256:[a-f0-9]{64}', b) for b in bases),
            'Unpinned build or runtime base')
    name = f'nexamall/{service}:' + revision
    subprocess.run(['docker', 'build', '--build-arg', 'SERVICE=' + service, '--build-arg',
                    'REVISION=' + revision, '--build-arg',
                    'PC_ACCOUNT=' + ('true' if service == 'identity' and os.environ.get('PC_ACCOUNT') == 'true'
                                     else 'false'), '-t', name, '.'], cwd=ROOT, check=True)
    image = json.loads(run('docker', 'image', 'inspect', name))[0]
    config = image['Config']
    require(config['User'] == '10001:10001' and
            config['Labels']['org.opencontainers.image.title'] == service + '-service' and
            config['Labels']['org.opencontainers.image.revision'] == revision, 'Wrong ' + service + ' build')
    return dict(name=name, revision=revision, id=image['Id'], size_bytes=image['Size'], bases=bases)


def check_bom(image, project, parts, document, service='identity'):
    deps = STANDALONE[service]
    forbidden = {s + '-service' for s in (*SERVICES, *STANDALONE) if s != service}
    if service == 'gateway':
        forbidden.update(('postgresql', 'spring-jdbc', 'spring-webmvc', 'mybatis', 'flyway-core'))
    require(project['name'] == 'nexamall' and parts.get(service + '-service') == project['version']
            and document['bomFormat'] == 'CycloneDX', 'Incomplete aggregate or image SBOM')
    packages = {c['name']: c.get('version') for c in document['components']}
    props = {p['name']: p['value'] for p in document['metadata']['component']['properties']}
    require(props['aquasecurity:trivy:ImageID'] == image['id'] and
            props['aquasecurity:trivy:Labels:org.opencontainers.image.revision'] == image['revision']
            and packages.get('libc6') and all(parts.get(k) and parts[k] == packages.get(k) for k in deps)
            and forbidden.isdisjoint(packages), service + ' SBOM mismatch')
    return {k: packages[k] for k in (*deps, 'libc6')}


def high_delta(reports):
    """Use the four-part M6-E key. A new finding need not be caused by new code."""
    previous = read(ROOT / 'docs/evidence/m6-e/summary.json')['versions'][BASELINE]['high']
    keys = ('vulnerability', 'component', 'installed', 'fixed')
    baseline = {tuple(v[k] for k in keys) for v in previous}
    require(len(baseline) == 15, 'Unexpected M6-E baseline')
    a = read(ROOT / 'docs/evidence/m7-a/summary.json')['gate']['high']
    prior = {tuple(v[k] for k in keys) for v in a}
    require(len(prior) == 15, 'Unexpected M7-A baseline')
    b = read(ROOT / 'docs/evidence/m7-b/summary.json')['gate']['high']
    inherited = {tuple(v[k] for k in keys) for v in b}
    require(len(inherited) == 15, 'Unexpected M7-B baseline')
    sources = {}
    for source, report in reports.items():
        for section in report['Results']:
            for v in section.get('Vulnerabilities', []):
                if v['Severity'] == 'HIGH':
                    key = (v['VulnerabilityID'], v['PkgName'], v['InstalledVersion'], v.get('FixedVersion', ''))
                    sources.setdefault(key, set()).add(source)
    rows = [dict(zip(keys, key), sources=sorted(names), in_m6_e=key in baseline, in_m7_a=key in prior,
                 in_m7_b=key in inherited)
            for key, names in sorted(sources.items())]
    if 'merchant' in reports:
        c = read(ROOT / 'docs/evidence/m7-c/summary.json')['gate']['high']
        existing = {tuple(v[k] for k in keys) for v in c}
        require(len(existing) == 15, 'Unexpected M7-C baseline')
        for row in rows:
            row['in_m7_c'] = tuple(row[k] for k in keys) in existing
    return rows


def scan_identity(image, summary):
    scan_service('identity', image, summary)


def scan_service(service, image, summary):
    sources = (*SERVICES, 'java', 'identity')
    if service == 'merchant':
        sources += ('gateway', 'merchant')
        gate = read(REPORTS / 'gateway-gate.json')
        require(gate['image']['revision'] == image['revision'], 'Gateway revision changed')
    elif service == 'gateway':
        sources += ('gateway',)
        gate = read(REPORTS / 'identity-gate.json')
        require(gate['image']['revision'] == image['revision'], 'Identity revision changed')
    else:
        require(service == 'identity', 'Unknown gate')
        gate = read(REPORTS / 'gate.json')
    require(gate['status'] == 'passed', 'Original scan failed')
    scanner = json.loads(run('trivy', 'version', '--format', 'json'))
    for db in ('VulnerabilityDB', 'JavaDB'):
        require(scanner[db] == gate['scanner'][db] and
                datetime.fromisoformat(scanner[db]['NextUpdate'].replace('Z', '+00:00')) >
                datetime.now(timezone.utc), 'Changed or expired ' + db)
    summary['scanner'] = scanner
    cdx = REPORTS / (service + '.cdx.json')
    output = REPORTS / (service + '-scan.json')
    trivy('image', cdx, 'cyclonedx', image['name'])
    summary['versions'] = check_bom(image, *bom(REPORTS / 'java.json'), read(cdx), service)
    trivy('image', output, 'json', image['name'])
    reports = {s: read(REPORTS / (s + '-scan.json')) for s in sources}
    require(reports[service]['Metadata']['ImageID'] == image['id'], 'Scanned a different image')
    summary['high'] = high_delta(reports)
    for source, report in reports.items():
        result = assess(report, source != 'java')
        summary[source] = result
        require(not result['blocking'], 'Fixable critical vulnerability in ' + source)
        if source != service:
            require(all(gate[source][k] == v for k, v in result.items()), 'Changed scan: ' + source)


def container(network, image, env, *options):
    # Pass ephemeral passwords by environment name only. No ports or host mounts.
    flags = [arg for key in env for arg in ('-e', key)]
    return subprocess.check_output(['docker', 'run', '--network', network, *options, *flags, image],
                                   env=dict(os.environ, **env), text=True, timeout=100).strip()


def wait_for(cid, *command):
    for _ in range(60):
        if subprocess.run(['docker', 'exec', cid, *command], timeout=5, stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL).returncode == 0:
            return
        time.sleep(1)
    raise TimeoutError('Container probe failed: ' + command[0])


def smoke(image_id):
    with ExitStack() as stack:
        db = container('none', 'postgres:17.12', dict(POSTGRES_PASSWORD=secrets.token_hex(24),
                                                      POSTGRES_INITDB_ARGS='--auth-host=scram-sha-256'),
                       '-d', '--tmpfs', '/var/lib/postgresql/data')
        stack.callback(run, 'docker', 'rm', '-fv', db)
        wait_for(db, 'pg_isready', '-h', '127.0.0.1', '-U', 'postgres')
        owner, app = secrets.token_hex(24), secrets.token_hex(24)
        psql = ['docker', 'exec', '-i', db, 'psql', '-XqAt', '-U', 'postgres', '-v', 'ON_ERROR_STOP=1']
        subprocess.run(psql, check=True, text=True, input=f"""
            CREATE ROLE identity_migrate LOGIN PASSWORD '{owner}';
            CREATE ROLE identity_app LOGIN PASSWORD '{app}';
            CREATE DATABASE identity OWNER identity_migrate;
            REVOKE ALL ON DATABASE postgres, template1, template0, identity FROM PUBLIC;
            GRANT CONNECT ON DATABASE identity TO identity_app, identity_migrate;
        """)
        run(*psql, '-d', 'identity', '-c', 'REVOKE CREATE ON SCHEMA public FROM PUBLIC')
        network = 'container:' + db
        key = subprocess.check_output(['openssl', 'genpkey', '-algorithm', 'RSA', '-pkeyopt', 'rsa_keygen_bits:2048'],
                                      stderr=subprocess.DEVNULL)
        env = dict(IDENTITY_SIGNING_KEY=b''.join(key.splitlines()[1:-1]).decode(),
                   IDENTITY_WRAP_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
                   SPRING_DATASOURCE_URL='jdbc:postgresql://127.0.0.1:5432/identity', IDENTITY_PORT='18080')
        container(network, image_id, dict(env, IDENTITY_MODE='migrate', SPRING_DATASOURCE_USERNAME='identity_migrate',
                                          SPRING_DATASOURCE_PASSWORD=owner), '--rm')
        migrations = int(run(*psql, '-d', 'identity', '-c',
                             'SELECT count(*) FROM public.flyway_schema_history WHERE success'))
        require(migrations >= 9, 'Incomplete migration history')
        cid = container(network, image_id, dict(env, SPRING_DATASOURCE_USERNAME='identity_app',
                                                SPRING_DATASOURCE_PASSWORD=app), '-d')
        stack.callback(run, 'docker', 'rm', '-fv', cid)
        wait_for(cid, 'bash', '-ec', r"""exec 3<>/dev/tcp/127.0.0.1/18080
            printf 'GET /health HTTP/1.1\r\nHost: 127.0.0.1:18080\r\nConnection: close\r\n\r\n' >&3
            read -r proto status text <&3
            test "$status" = 200""")
        runtime = json.loads(run('docker', 'inspect', cid))[0]
        processes = run('docker', 'top', cid, '-eo', 'pid,uid,comm').splitlines()
        require(runtime['Image'] == image_id and not runtime['Mounts'] and
                [str(runtime['State']['Pid']), '10001', 'java'] in [p.split() for p in processes],
                'Unexpected identity runtime')
        return dict(uid=10001, pid1='java', mounts=[], migrations=migrations, health=200)


if __name__ == '__main__':
    summary = dict(status='incomplete', baseline=BASELINE)
    try:
        summary['image'] = build()
        scan_identity(summary['image'], summary)
        summary['runtime'] = smoke(summary['image']['id'])
        summary['status'] = 'passed'
        print('Identity', summary['image'], summary['runtime'], summary['versions'], summary['identity'])
        print('HIGH across all reports', len(summary['high']),
              'outside M6-E baseline', sum(not row['in_m6_e'] for row in summary['high']))
    finally:
        (REPORTS / 'identity-gate.json').write_text(json.dumps(summary, indent=2), encoding='utf-8')
