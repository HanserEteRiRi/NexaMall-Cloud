"""Signed delivery rehearsal in one disposable runner. No credentials, tags or keys as input."""
from contextlib import contextmanager
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time

import approval
import broker
import cluster
import database
import identity
import lab
import matrix
import migrate
import oci
import releases
import resident
import rollout
import settlement
import signing
import verified
from lab import HOME, ROOT, require, run


def capacity():
    return dict(at_ms=settlement.now(), cpu=os.cpu_count(), available_gib=round(lab.headroom(), 2),
                disk_gib=round(shutil.disk_usage(lab.docker_disk()).free / 2**30, 2))


@contextmanager
def isolated(row):
    lab.preflight(cold=True)
    require(not HOME.exists() and not lab.nodes(), 'Lab already exists')
    row.update(removed=False, start=capacity())
    try:
        cluster.create()
        cluster.check()
        row.update(ids=lab.owned(), running=capacity())
        yield
    except Exception as exc:
        row['error'] = type(exc).__name__
        if (HOME / 'nodes.json').is_file():
            lab.owned()
            for ns in (lab.APPS, lab.INFRA):
                print(lab.k('-n', ns, 'get', 'pods,jobs,deployments', '-owide'))
            print(releases.helm('list', '--all'))
        raise
    finally:
        if (HOME / 'nodes.json').is_file():
            cluster.delete()
        row.update(removed=not HOME.exists() and not lab.nodes(), end=capacity())
    require(row['removed'], 'Missing cluster cleanup')


def exercise(cid, bundles, evidence):
    old, candidate = bundles
    single = lab.single_node()
    node = None if single else lab.NAME + '-worker'
    initial = old if single else candidate
    total = len(matrix.SINGLE) + 4 if single else len(matrix.MULTI) + 1
    with isolated(evidence):
        identity.setup()
        identity.permissions()
        lab.load_images(identity.PG, broker.IMAGE)
        verified.preload(cid, bundles if single else [candidate])
        database.postgres(node)
        database.initialize()
        broker.broker(node)
        broker.topics()
        migrate.runner()
        for service in (*releases.SERVERS, 'trade'):
            initial.deploy(service)
        evidence.update(installed=capacity(), seed=settlement.seed(total))
        with resident.client(node) as post:
            if single:
                rollout.run(old, candidate, post, total, evidence.setdefault('upgrade', {}))
            else:
                evidence['normal'] = settlement.Order(1, total, post, candidate.command).run()
            evidence.update(before_faults=capacity(), cases={})
            matrix.run(candidate, post, evidence['cases'])
        evidence['verified'] = capacity()


def processes(evidence):
    migrate.verify_images()
    for name in ('workers', 'due', 'takeover', 'early'):
        lab.preflight()
        start = time.monotonic()
        subprocess.run([sys.executable, 'scripts/verify_' + name + '.py'], cwd=ROOT, check=True, timeout=480)
        evidence[name] = dict(passed=True, seconds=round(time.monotonic()-start, 2))
        migrate.verify_images()


def main():
    require(lab.single_node() and os.environ.get('GITHUB_REF') == 'refs/heads/main' and
            os.environ.get('GITHUB_SHA') == migrate.REV, 'Disposable main runner only')
    migrate.require_revision()
    lab.preflight(cold=True)
    output = Path(os.environ['RUNNER_TEMP']) / 'delivery'
    output.mkdir()
    evidence = dict(revision=migrate.REV, base=oci.BASE, node=cluster.NODE, calico=cluster.SHA,
                    start=capacity(), stages={}, passed=False, cleanup={})
    bundles = []

    def save():
        (output / 'delivery.json').write_text(json.dumps(evidence, indent=2), encoding='utf-8')

    try:
        with oci.temporary() as (registry, cid), signing.session() as signer:
            keys = signer.exe.parent
            evidence.update(trust=signer.info, registry=run('docker', 'inspect', '--format', '{{.Image}}', cid))
            for revision in (oci.BASE, migrate.REV):
                print('::group::Delivery gates', revision)
                directory = output / revision
                report = approval.approve(registry, revision, directory)
                bundle = verified.Bundle(registry, signer, report, directory)
                bundles.append(bundle)
                evidence['stages'][revision] = bundle.evidence
                save()
                print('::endgroup::')
                print('Signed', revision, bundle.approved, report['origins'])
            for ref in (identity.PG, broker.IMAGE):
                run('docker', 'pull', ref, timeout=300)
            for topology in ('single', 'multi'):
                os.environ['NM_TOPOLOGY'] = topology
                print('::group::Exercise', topology)
                exercise(cid, bundles, evidence.setdefault(topology, {}))
                save()
                print('::endgroup::')
        evidence['cleanup'] = dict(keys=not keys.exists(), registry=not run(
            'docker', 'ps', '-aq', '--filter', 'id=' + cid), lab=not HOME.exists() and not lab.nodes())
        require(all(evidence['cleanup'].values()), 'Unconfirmed cleanup')
        processes(evidence.setdefault('processes', {}))
        evidence.update(passed=True, end=capacity())
    finally:
        save()


if __name__ == '__main__':
    main()
