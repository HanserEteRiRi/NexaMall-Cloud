"""Only stage the verified build. Never copy a workspace or infer entries from request paths."""
import base64
import hashlib
from pathlib import Path
import re
from urllib.error import HTTPError
from urllib.request import build_opener, ProxyHandler, HTTPRedirectHandler

from manifest import GATEWAY, ISSUER, WORKLOADS

ROOT = Path(__file__).resolve().parents[2]
AREAS = ("buyer", "merchant", "platform", "account")


def digest(data):
    return hashlib.sha256(data).hexdigest()


def files(area, root=ROOT, gateway=GATEWAY):
    source = root / "web/apps" / (area if area == "account" else area + "-pc") / "dist"
    if area not in AREAS or source.is_symlink() or not source.is_dir():
        raise ValueError("Missing web origin")
    result = {}
    for file in source.rglob("*"):
        name = file.relative_to(source).as_posix()
        if file.is_symlink():
            raise ValueError("Unexpected link")
        if name == "assets" and file.is_dir():
            continue
        if not file.is_file() or not re.fullmatch(
                r"(?:index\.html|\.gateway-origin|assets/[\w-]+-[\w-]{8,}\.(?:js|css))", name, re.ASCII):
            raise ValueError("Unexpected build content")
        result[name] = file.read_bytes()
    if result.get(".gateway-origin") != (None if area == "account" else gateway.encode()):
        raise ValueError("Gateway mismatch")
    prefix = "/account/" if area == "account" else "/"
    refs = re.findall(r'(?:src|href)="([^"]+)"', result["index.html"].decode())
    assets = {prefix + name for name in result if name.startswith("assets/")}
    if set(refs) != assets or not any(ref.endswith(".js") for ref in refs):
        raise ValueError("Page references do not match packaged assets")
    return result


def inventory(gateway=GATEWAY):
    source = (ROOT / "web/scripts/callback.js").read_text(encoding="utf-8").strip().encode()
    allow = "'sha256-" + base64.b64encode(hashlib.sha256(source).digest()).decode() + "'"
    for server in ("web/scripts/serve.mjs", "deploy/pc/runtime/PcServer.java"):
        if allow not in (ROOT / server).read_text(encoding="utf-8"):
            raise ValueError("Callback CSP mismatch")
    result = {}
    for area in AREAS:
        bundle = files(area, gateway=gateway)
        if area != "account":
            head = bundle["index.html"].split(b'<script type="module"', 1)[0]
            if b"<head>" not in head or b'<script type="module"' not in bundle["index.html"]:
                raise ValueError("Missing HTML head")
            if b"<script>" + source + b"</script>" not in head:
                raise ValueError("Callback cleanup must run before the module")
        result[area] = {k: digest(v) for k, v in bundle.items()}
    return result


class LocalOnly(HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


def verify_http(expected):
    opener = build_opener(ProxyHandler({}), LocalOnly())
    checks = {}
    for area in AREAS:
        identity = area == "account"
        base = ISSUER if identity else "http://127.0.0.1:" + str(WORKLOADS[area + "-pc"]["ports"][0])
        prefix = "/account/" if identity else "/"
        paths = (["/account/buyer/ja/login", "/account/merchant/en/register", "/account/platform/zh-CN/login"]
                 if identity else ["/", "/callback", "/connect"])
        urls = {path: expected[area]["index.html"] for path in paths}
        for name, checksum in expected[area].items():
            if name.startswith("assets/"):
                urls[prefix + name] = checksum
        for path, checksum in urls.items():
            with opener.open(base + path, timeout=5) as response:
                policy = response.headers.get("Content-Security-Policy", "")
                if (response.status != 200 or digest(response.read()) != checksum or "default-src 'none'" not in policy
                        or (not identity and (GATEWAY not in policy or "script-src-elem 'self' 'sha256-" not in policy))
                        or "unsafe-inline" in policy or "no-store" not in response.headers["Cache-Control"]):
                    raise RuntimeError("Unexpected web response for " + area)
        deny = {prefix + "assets/missing.js", "/.gateway-origin", "/deliver"}
        for other in AREAS:
            for name in expected[other]:
                if name.startswith("assets/") and name not in expected[area]:
                    deny.add(prefix + name)
        for path in deny:
            try:
                with opener.open(base + path, timeout=4) as response:
                    # A PC deep link may serve the SPA shell, never an inbox handler.
                    if path != "/deliver" or identity or digest(response.read()) != expected[area]["index.html"]:
                        raise RuntimeError("Unexpected accessible asset for " + area)
            except HTTPError as failure:
                if failure.code not in (400, 401, 403, 404, 405):
                    raise
                failure.close()
        checks[area] = {"matched": len(urls), "excluded": len(deny)}
    return checks


if __name__ == "__main__":
    import json
    print("pc pages", json.dumps(inventory(), sort_keys=True, separators=(",", ":")))
