"""Exercise identity and permission Job generation without a cluster."""
import base64
import json
import os
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import database
import identity
import migrate


class IdentityTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch('builtins.print'))

    def test_credentials(self):
        accounts, secrets = set(), {}

        def apply(*objects, private=False):
            for obj in objects:
                name = obj['metadata']['name']
                if obj['kind'] == 'ServiceAccount':
                    self.assertFalse(obj['automountServiceAccountToken'])
                    accounts.add(name)
                elif obj['kind'] == 'Secret':
                    self.assertTrue(private)
                    secrets['secret/' + name] = obj

        with patch('identity.apply', side_effect=apply), patch('identity.k', return_value=''):
            identity.setup()
        for name in ('trade-api', 'trade-worker', 'payment-worker'):
            self.assertIn(name, accounts)
            data = secrets['secret/' + name]['data']
            self.assertEqual(base64.b64decode(data['username']).decode(), name.replace('-', '_'))
        with patch('database.get', side_effect=lambda key, ns: secrets[key]), patch('database.apply') as submit, \
                patch('database.wait_for'), patch('database.k'):
            database.initialize()
            credentials, job = submit.call_args_list
            self.assertTrue(credentials.kwargs['private'])
            manifest = json.dumps(job.args[0])
            for key, encoded in credentials.args[0]['data'].items():
                self.assertNotIn(encoded, manifest)
                self.assertNotIn(base64.b64decode(encoded).decode(), manifest)
                self.assertEqual(encoded, secrets['secret/' + key.replace('_', '-')]['data']['password'])
            self.assertEqual(len(credentials.args[0]['data']), len(secrets) - 1)
            secrets['secret/trade-worker']['data']['password'] = secrets['secret/trade-api']['data']['password']
            with self.assertRaisesRegex(RuntimeError, 'credential reuse'):
                database.initialize()
            self.assertEqual(submit.call_count, 2)

    def test_runtime_probes_use_matching_account_and_secret(self):
        with patch('migrate.job', return_value='permissions-ok') as job:
            for service, roles in identity.RUNTIME_ROLES.items():
                for role in roles:
                    migrate.rights(service, role)
                    _, account, container, _ = job.call_args.args
                    self.assertEqual(account, service + '-' + role)
                    for var in container['env']:
                        self.assertEqual(var['valueFrom']['secretKeyRef']['name'], account)
                    script = container['command'][-1].lower()
                    for probe in ('for update', 'delete from', 'flyway_schema_history', 'create table',
                                  'alter table', 'permission denied for database'):
                        self.assertIn(probe, script)
