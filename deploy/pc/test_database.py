import hashlib
import unittest

from database import Databases, HERE, RUNTIME, VERSIONS, job


class DatabaseTests(unittest.TestCase):
    def test_migration_and_seed_have_no_server_configuration(self):
        for name, app in RUNTIME.items():
            for mode in ("migrate", "prepare"):
                if (name, mode) == ("merchant", "prepare"):
                    with self.assertRaises(ValueError):
                        job(name, mode)
                    continue
                env = job(name, mode)
                self.assertEqual(len(env), 3)
                self.assertNotEqual(env["SPRING_DATASOURCE_USERNAME"], app)
                self.assertEqual(env["SPRING_DATASOURCE_USERNAME"],
                                 name + ("_seed" if mode == "prepare" else "_migrate"))
                self.assertIn(mode, env.values())
                self.assertFalse(any("PORT" in key or "KEY" in key for key in env))

    def test_failed_repeat_closes_the_start_gate(self):
        def offline(*_):
            raise RuntimeError("offline")
        lab = Databases(offline, offline)
        lab.ready = True
        lab.passwords["identity_migrate"] = "unused"
        with self.assertRaisesRegex(RuntimeError, "offline"):
            lab.migrate()
        for db in RUNTIME:
            with self.assertRaisesRegex(RuntimeError, "incomplete"):
                lab.runtime(db)
        with self.assertRaisesRegex(RuntimeError, "incomplete"):
            lab.prepare()

    def test_accepted_migrations_are_unchanged(self):
        # Digests of normalized, ordered path and SQL pairs from d75aa72.
        hashes = {'identity': '99b6f3f52f4b929b1816173723b6bc21add111d712305609215cd69b8b6a696e',
                  'merchant': 'dc60574198556ee5e4f3deedb887f495f63b14f5d0c8dfc174c3f7fd4461b4a2',
                  'trade': 'cb5894050163e40630d32d6292294f82a7da6e9542cf4201e351d11fb53bb294'}
        for db, limit in VERSIONS.items():
            folder = HERE.parents[1] / (db + "-service/src/main/resources/db/migration")
            digest = hashlib.sha256()
            for index in range(1, limit + 1):
                path, = folder.glob(f"V{index}__*.sql")
                digest.update((path.name + "\0" + path.read_text(encoding="utf-8") + "\0").encode())
            self.assertEqual(digest.hexdigest(), hashes[db])
