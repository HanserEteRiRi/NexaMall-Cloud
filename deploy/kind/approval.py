"""The historical checkout is only admitted through this two-version experiment."""
from contextlib import contextmanager
import os
from pathlib import Path
import tempfile

import delivery_gate
import lab
import migrate
import oci
from lab import ROOT, SERVICES, require, run


@contextmanager
def checkout(revision):
    migrate.require_revision()
    delivery_gate.clean(ROOT, migrate.REV)
    require(migrate.REV != oci.BASE and revision in (oci.BASE, migrate.REV), 'Unapproved commit')
    if revision == migrate.REV:
        yield ROOT
        return
    require(os.environ.get('GITHUB_ACTIONS') == 'true', 'Historical build only on the isolated runner')
    with tempfile.TemporaryDirectory(dir=os.environ['RUNNER_TEMP']) as tmp:
        path = Path(tmp) / 'baseline'
        run('git', '-C', str(ROOT), 'worktree', 'add', '--detach', str(path), oci.BASE)
        try:
            yield path
        finally:
            run('git', '-C', str(ROOT), 'worktree', 'remove', str(path))


def approve(registry, revision, output):
    lab.preflight()
    with checkout(revision) as root:
        report = delivery_gate.build(root, revision, output)
        delivery_gate.verify(report, revision, output)
        origins = {}
        for service in SERVICES:
            image = report['images'][service]
            item = registry.stage(service, image, revision)
            require(item['config'] == image['id'], 'Gate/config mismatch')
            registry.check(service, revision, item)
            origins[service] = item
        delivery_gate.verify(report, revision, output)
        delivery_gate.clean(root, revision)
        report['origins'] = origins
        (output / 'approved.json').write_bytes(oci.encode(report))
        return report
