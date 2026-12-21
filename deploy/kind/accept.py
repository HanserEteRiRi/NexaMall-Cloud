"""Serial clean-room acceptance. Keep failed state for inspection, never auto-retry commands."""
import sys

import broker
import cluster
import database
import identity
import migrate
import network
import recover
import releases
import scenario
from lab import NAME, apply, headroom, load_images, owned, require


def acceptance():
    steps = [
        cluster.create, cluster.check, identity.setup, identity.permissions,
        lambda: load_images(identity.PG, broker.IMAGE), identity.rotation,
        database.postgres, database.initialize, broker.broker, broker.topics,
        migrate.load, migrate.check, releases.install,
        lambda: apply(*network.policies()), network.verify, releases.audit,
        scenario.begin, lambda: recover.recover(True), scenario.finish, scenario.replay,
    ]
    for number, step in enumerate(steps, 1):
        print(f'{NAME} [{number}/{len(steps)}] {step.__module__}.{step.__name__}', flush=True)
        if number > 1:
            owned()
        require(headroom() >= 8, 'Low memory, stop before next step')
        step()
    print('Passed. Inspect evidence before running cluster.py delete.')


if __name__ == '__main__':
    if len(sys.argv) != 1:
        raise SystemExit('No options. Use a fresh NM_LAB.')
    acceptance()
