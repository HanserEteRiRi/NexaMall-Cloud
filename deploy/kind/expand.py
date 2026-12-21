"""Expand only. All payment writes other than the lab marker go through the application."""
import json

import migrate
import releases
from lab import require
from migrate import history, sql


def revisions():
    rows = json.loads(releases.helm('list', '-o', 'json'))
    require(len(rows) == 4 and all(row['status'] == 'deployed' for row in rows), 'Incomplete releases')
    return {row['name']: int(row['revision']) for row in rows}


def backfill():
    rows = sql('payment', """WITH filled AS
                (UPDATE payment.orders SET delivery_marker=1 WHERE delivery_marker IS NULL RETURNING 1)
                SELECT count(*) FROM filled;""")
    return int(rows)


def verify_history(before, after):
    require(len(before) == 6 and all(line.endswith('|t') for line in before)
            and after[:-1] == before and after[-1].startswith('7|7|') and after[-1].endswith('|t'),
            'Unexpected payment migration history')


def precheck(bundle, *, broken=False):
    migrate.migrate('payment', fail=broken, verified=bundle)
    # The injected Job is expected to fail with exactly the fixture SQL error.
    require(not broken, 'Rollout blocked by V999')


def promote(bundle, *, broken=False):
    precheck(bundle, broken=broken)
    bundle.deploy('payment')


def run(old, candidate, original):
    old.audit('payment')
    baseline = revisions()
    before = history('payment').splitlines()
    precheck(candidate)
    after = history('payment').splitlines()
    verify_history(before, after)
    try:
        promote(candidate, broken=True)
    except RuntimeError as exc:
        if str(exc) != 'Rollout blocked by V999':
            raise
    else:
        raise RuntimeError('Failed migration did not block promotion')
    precheck(candidate)
    require(history('payment').splitlines() == after and revisions() == baseline,
            'Migration retry or failed release changed history')
    old.audit('payment')
    require(original.verify()['purchase'] == original.purchase, 'Lost original payment')
    changes = [backfill(), backfill()]
    require(changes == [1, 0], 'Backfill must be repeatable')
    return dict(before=before, expanded=after, failed='V999 division by zero', versions=baseline,
                markerWrites=changes, oldPurchase=original.purchase)


def after_rollback(expected, count):
    require(history('payment').splitlines() == expected, 'Database was rolled back')
    writes = [backfill(), backfill()]
    require(writes == [count - 1, 0] and sql('payment', 'SELECT count(*) FROM payment.orders '
            'WHERE delivery_marker=1') == str(count), 'Old client write or incremental backfill failed')
    return writes
