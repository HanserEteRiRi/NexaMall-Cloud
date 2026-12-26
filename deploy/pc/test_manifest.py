"""Offline checks for the isolated deployment contract."""
import unittest
from copy import deepcopy

from manifest import CALLBACKS, COMPOSE_ONLY, GATEWAY, ISSUER, WORKLOADS, validate


class ProfileTests(unittest.TestCase):
    def test_browser_and_internal_addresses_are_distinct(self):
        validate()
        self.assertEqual(ISSUER, "http://127.0.0.1:9081")
        self.assertEqual(GATEWAY, "http://127.0.0.1:9080")
        self.assertTrue(set(COMPOSE_ONLY).isdisjoint(WORKLOADS))
        for port, area in enumerate(("buyer", "merchant", "platform"), 9101):
            name = area + "-pc"
            self.assertEqual(CALLBACKS[name], f"http://127.0.0.1:{port}/callback")
            self.assertEqual(WORKLOADS[name]["env"], {"PC_AREA": area, "NM_PC_NETWORK": "isolated"})
            self.assertEqual(WORKLOADS[name]["ports"], [port])
        for name, spec in WORKLOADS.items():
            self.assertEqual(spec["dns"], name + ".pc.svc.cluster.local")
            self.assertNotIn(9600, spec["ports"])

    def test_endpoint_roles(self):
        self.assertEqual(WORKLOADS["identity"]["env"]["IDENTITY_PORT"], "9081")
        for client, key, server in (
            ("gateway", "IDENTITY_PORT", "identity"),
            ("gateway", "MERCHANT_PORT", "merchant"),
            ("gateway", "ORDER_PORT", "trade"),
            ("trade", "NM_GRPC_PORT", "identity"),
            ("merchant", "NM_MERCHANT_GRPC_PORT", "identity"),
        ):
            port = int(WORKLOADS[client]["env"][key])
            self.assertEqual(WORKLOADS[server]["callers"][port], client)

    def test_database_scope(self):
        users = {"identity": "identity_app", "merchant": "merchant_app", "trade": "trade_reader"}
        for name, spec in WORKLOADS.items():
            env = spec["env"]
            self.assertNotIn("SPRING_DATASOURCE_PASSWORD", env)
            if name in users:
                self.assertEqual(spec["db"], name)
                self.assertEqual(env["SPRING_DATASOURCE_USERNAME"], users[name])
                self.assertEqual(env["SPRING_DATASOURCE_URL"],
                                 f"jdbc:postgresql://postgres.pc.svc.cluster.local:5432/{name}")
            else:
                self.assertIsNone(spec["db"])
                self.assertFalse(any(k.startswith("SPRING_DATASOURCE") for k in env))

    def test_missing_duplicate_or_extra(self):
        pairs = list(WORKLOADS.items())
        for invalid in (pairs[:-1], pairs + pairs[:1], pairs + [("channel", {})]):
            with self.assertRaises(ValueError):
                validate(invalid)

    def test_reject_crossed_ports_modes_and_overrides(self):
        for name, key, value in (
            ("identity", "IDENTITY_PORT", "9441"), ("gateway", "IDENTITY_PORT", "9081"),
            ("trade", "NM_GRPC_PORT", "9443"), ("merchant", "NM_MERCHANT_GRPC_PORT", "9442"),
            ("trade", "TRADE_ROLE", "worker"), ("merchant", "MERCHANT_MODE", "migrate"),
            ("identity", "IDENTITY_MODE", "bootstrap"), ("merchant-pc", "PC_AREA", "buyer"),
            ("gateway", "SERVER_ADDRESS", "0.0.0.0"), ("trade", "NM_PC_NETWORK", None),
        ):
            with self.subTest(name=name, key=key), self.assertRaises(ValueError):
                changed = deepcopy(WORKLOADS)
                env = changed[name]["env"]
                if value is None:
                    del env[key]
                else:
                    env[key] = value
                validate(changed)
        changed = deepcopy(WORKLOADS)
        changed["gateway"]["ports"] = [9081]
        with self.assertRaises(ValueError):
            validate(changed)
