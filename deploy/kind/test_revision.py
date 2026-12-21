"""Offline fixtures only. No release, Git, Docker or Kubernetes command is executed."""
from contextlib import ExitStack
import json
import os
from pathlib import Path
import unittest
from unittest.mock import patch

os.environ.setdefault('NM_LAB', 'nm6b-00000000')
import accept
import balance
import migrate
import releases

SAMPLE = '0123456789abcdef' * 2 + '01234567'
DIGEST = 'sha256:' + 'a' * 64
REF = 'nexamall/inventory:' + SAMPLE


class RevisionTests(unittest.TestCase):
    def setUp(self):
        self.build = dict(name=REF, id=DIGEST, revision=SAMPLE, dirty=False)
        self.labels = {'org.opencontainers.image.revision': SAMPLE,
                       'org.opencontainers.image.title': 'inventory-service'}
        self.info = dict(Id=DIGEST, RepoTags=[REF], Config=dict(User='10001:10001', Labels=self.labels))
        self.node = dict(id=DIGEST, repoTags=['docker.io/' + REF])
        self.head = SAMPLE

        def run(*args):
            if args[0] == 'git':
                self.assertEqual(args[-2:], ('rev-parse', 'HEAD'))
                return self.head
            if args == ('docker', 'image', 'inspect', REF):
                return json.dumps([self.info])
            self.assertEqual(args, ('docker', 'exec', 'worker', 'crictl', 'images', '-o', 'json'))
            return json.dumps(dict(images=[self.node]))

        ctx = ExitStack()
        self.addCleanup(ctx.close)
        ctx.enter_context(patch.multiple(migrate, REV=SAMPLE, SERVICES=('inventory',), run=run))
        ctx.enter_context(patch('migrate.local_docker'))
        ctx.enter_context(patch('migrate.owned', return_value={'worker': 'test'}))
        ctx.enter_context(patch.object(Path, 'is_file', return_value=True))
        ctx.enter_context(patch.object(Path, 'read_text', side_effect=lambda **kw: json.dumps(self.build)))
        ctx.enter_context(patch('lab.preflight'))
        ctx.enter_context(patch('balance.preflight'))
        ctx.enter_context(patch('accept.print'))

    def test_provenance_chain(self):
        self.assertEqual(migrate.verify_images(nodes=True), {'docker.io/' + REF: DIGEST})
        for obj, key, value in (
                (self.build, 'name', 'other'), (self.build, 'revision', 'f' * 40),
                (self.build, 'dirty', True), (self.build, 'id', 'sha256:' + 'b' * 64),
                (self.info, 'RepoTags', []), (self.info['Config'], 'User', 'root'),
                (self.labels, 'org.opencontainers.image.revision', 'f' * 40),
                (self.labels, 'org.opencontainers.image.title', 'trade-service'),
                (self.node, 'id', 'sha256:' + 'c' * 64)):
            with self.subTest(field=key), patch.dict(obj, {key: value}), self.assertRaises(RuntimeError):
                migrate.verify_images(nodes=True)
        with patch.object(Path, 'is_file', return_value=False), self.assertRaisesRegex(RuntimeError, 'Missing'):
            migrate.verify_images()

    def test_invalid_revision_prevents_cluster_creation(self):
        for revision in ('', SAMPLE[:8], SAMPLE.upper(), migrate.OBSOLETE, 'f' * 40):
            with self.subTest(revision=revision), patch.object(migrate, 'REV', revision), \
                    patch('accept.cluster.create', new=self.fail), self.assertRaisesRegex(RuntimeError, 'NM_REVISION'):
                accept.acceptance(True)

    def test_wrong_node_blocks_migration_install_and_upgrade(self):
        self.node['id'] = 'wrong'
        with patch('migrate.runner') as runner, patch('releases.runner') as install, \
                patch('releases.helm') as deploy, patch('balance.helm') as upgrade:
            for operation in (migrate.check, releases.install, lambda: releases.deploy('inventory'),
                              lambda: balance.upgrade('inventory', 'server.replicas=2')):
                with self.assertRaisesRegex(RuntimeError, 'Image ID mismatch'):
                    operation()
            for action in (runner, install, deploy, upgrade):
                action.assert_not_called()

    def test_upgrade_rejects_revision_override(self):
        with patch('balance.helm') as helm, self.assertRaisesRegex(RuntimeError, 'override'):
            balance.upgrade('inventory', 'server.replicas=2,revision=' + 'a' * 40)
        helm.assert_not_called()
