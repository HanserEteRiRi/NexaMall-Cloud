"""Offline controls, without Docker, credentials or registered browser ports."""
import json
from types import SimpleNamespace
import unittest
from unittest.mock import patch

from lab import Lab, browser_port, preflight


class BoundaryTest(unittest.TestCase):
    def test_local_or_unrelated_environment_fails_before_docker(self):
        with patch.dict("os.environ", {"GITHUB_REPOSITORY": "different"}, clear=True):
            with self.assertRaisesRegex(RuntimeError, "original"):
                preflight()
        for port in (5432, 9441, 9445, 9600):
            with self.assertRaisesRegex(RuntimeError, "browser"):
                with browser_port("127.0.0.1", port):
                    self.fail("Private listener forwarded")

    def test_browser_cannot_address_an_arbitrary_mailbox_or_skip_outage(self):
        lab = Lab.__new__(Lab)
        for mailbox in ("other", "identity", "merchant"):
            with self.assertRaisesRegex(RuntimeError, "recipient"):
                lab.take(mailbox, "unrelated")
        with self.assertRaisesRegex(RuntimeError, "step"):
            lab.controls(SimpleNamespace(stdout=[json.dumps({"cmd": "done"})]))

    def test_inbox_rejects_another_account_domain(self):
        lab = Lab.__new__(Lab)
        lab.ids = {"identity-mail": "private"}
        message = b"MERCHANT" + bytes([10]) + b"LOGIN" + bytes([10]) + b"orders@example.invalid" + bytes([10]) + b"unused"
        with patch("lab.subprocess.run", return_value=SimpleNamespace(returncode=0, stdout=message)):
            with self.assertRaisesRegex(RuntimeError, "Wrong letter"):
                lab.take("identity", "orders@example.invalid")
