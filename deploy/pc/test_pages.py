from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase

from manifest import GATEWAY
from pages import files


class PagesTest(TestCase):
    def test_only_the_selected_gateway_and_exact_assets_are_packaged(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            dist = root / "web/apps/buyer-pc/dist"
            (dist / "assets").mkdir(parents=True)
            script = "assets/index-abcdefgh.js"
            (dist / script).write_bytes(b"script")
            (dist / "index.html").write_text(f'<script src="/{script}"></script>', encoding="utf-8")
            marker = dist / ".gateway-origin"
            for value in [None, "http://127.0.0.1:9082", "http://other.invalid"]:
                if value:
                    marker.write_text(value, encoding="utf-8")
                with self.assertRaises(ValueError):
                    files("buyer", root)
            marker.write_text(GATEWAY, encoding="utf-8")
            self.assertEqual(files("buyer", root)[script], b"script")
            for extra in ["assets/index-abcdefgh.js.map", "extra.pem", "assets/index-unlisted.js"]:
                (dist / extra).write_bytes(b"extra")
                with self.assertRaises(ValueError):
                    files("buyer", root)
                (dist / extra).unlink()
            (dist / script).unlink()
            with self.assertRaises(ValueError):
                files("buyer", root)
