"""Serial clean-room acceptance. Keep failed state for inspection, never auto-retry commands."""
import sys

import broker
import cluster
import database
import identity
import lab
import migrate
import network
import recover
import releases
import scenario
from lab import NAME, load_images, owned


def preflight(*, cold):
    if cold:
        migrate.require_revision()
    lab.preflight(cold=cold)
    if cold:
        migrate.verify_images()


def acceptance(install_only=False):
    steps = [
        cluster.create, cluster.check, identity.setup, identity.permissions,
        lambda: load_images(identity.PG, broker.IMAGE), identity.rotation,
        database.postgres, database.initialize, broker.broker, broker.topics,
        migrate.load, migrate.check, releases.install,
        releases.lifecycle, network.verify, releases.audit,
    ]
    if not install_only:
        steps.extend([scenario.begin, lambda: recover.recover(True), scenario.finish, scenario.replay])
    for number, step in enumerate(steps, 1):
        print(f'{NAME} [{number}/{len(steps)}] {step.__module__}.{step.__name__}', flush=True)
        if number > 1:
            owned()
        preflight(cold=number == 1)
        step()
    print('Passed. Inspect evidence before running cluster.py delete.')


if __name__ == '__main__':
    if sys.argv[1:] not in ([], ['--install']):
        raise SystemExit('Use a fresh NM_LAB and optional --install')
    acceptance('--install' in sys.argv)
