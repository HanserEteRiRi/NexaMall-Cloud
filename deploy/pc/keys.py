"""Ephemeral credentials for one isolated image rehearsal. Never print env or archives."""
import argparse
import base64
import io
from pathlib import Path
import secrets
import subprocess
import tarfile
import tempfile

from manifest import dns


_USAGE = {"identity": "serverAuth", "gateway": "clientAuth",
          "merchant": "serverAuth,clientAuth", "trade": "serverAuth,clientAuth"}
_FILES = ("ca.pem", "cert.pem", "key.pem")


def _openssl(directory, *args, reject=False):
    result = subprocess.run(["openssl", *args], cwd=directory, capture_output=True,
                            stdin=subprocess.DEVNULL, timeout=30)
    if (result.returncode != 0) != reject:
        raise RuntimeError(f"Unexpected OpenSSL {args[0]} result")
    return result.stdout


def _key(directory, name):
    _openssl(directory, "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048",
             "-out", name)


def _bundle(directory):
    # docker cp -a - <container>:/ must not change the ownership of /run.
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w") as tar:
        folder = tarfile.TarInfo("run/tls")
        folder.type = tarfile.DIRTYPE
        folder.uid = folder.gid = 10001
        folder.mode = 0o700
        tar.addfile(folder)
        for name in _FILES:
            content = (directory / name).read_bytes()
            item = tarfile.TarInfo(f"run/tls/{name}")
            item.uid = item.gid = 10001
            item.mode = 0o400
            item.size = len(content)
            tar.addfile(item, io.BytesIO(content))
    return data.getvalue()


class Keys:
    def __init__(self):
        self._archives = {}
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            _key(directory, "signing.key")
            signing = _openssl(directory, "pkcs8", "-topk8", "-nocrypt", "-in", "signing.key",
                               "-outform", "DER")
            public = _openssl(directory, "pkey", "-in", "signing.key", "-pubout", "-outform", "DER")
            self._issuer = dict(IDENTITY_SIGNING_KEY=base64.b64encode(signing).decode("ascii"),
                                IDENTITY_WRAP_KEY=base64.b64encode(secrets.token_bytes(32)).decode("ascii"))
            self._public = dict(IDENTITY_PUBLIC_KEY=base64.b64encode(public).decode("ascii"))

            _key(directory, "ca.key")
            _openssl(directory, "req", "-new", "-x509", "-key", "ca.key", "-days", "1",
                     "-subj", "/CN=PC rehearsal", "-addext", "basicConstraints=critical,CA:TRUE,pathlen:0",
                     "-addext", "keyUsage=critical,keyCertSign", "-out", "ca.pem")
            for serial, (role, usage) in enumerate(_USAGE.items(), 1):
                _key(directory, "key.pem")
                _openssl(directory, "req", "-new", "-key", "key.pem", "-subj", f"/CN={dns(role)}",
                         "-out", "leaf.csr")
                (directory / "leaf.ext").write_text(
                    "basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature\n"
                    f"subjectAltName=DNS:{dns(role)}\nextendedKeyUsage={usage}\n", encoding="ascii")
                _openssl(directory, "x509", "-req", "-in", "leaf.csr", "-CA", "ca.pem",
                         "-CAkey", "ca.key", "-set_serial", str(serial), "-days", "1",
                         "-extfile", "leaf.ext", "-out", "cert.pem")
                self._archives[role] = _bundle(directory)

    def env(self, role):
        if role not in self._archives:
            raise ValueError("Unknown service")
        return dict(self._issuer if role == "identity" else self._public)

    def archive(self, role):
        return self._archives[role]


def _check(ok):
    if not ok:
        raise RuntimeError("PC credential self-test failed")


def _self_test():
    keys = Keys()
    with tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)
        issuer = keys.env("identity")
        _check(issuer.keys() == {"IDENTITY_SIGNING_KEY", "IDENTITY_WRAP_KEY"})
        _check(len(base64.b64decode(issuer["IDENTITY_WRAP_KEY"], validate=True)) == 32)
        signing = base64.b64decode(issuer["IDENTITY_SIGNING_KEY"], validate=True)
        (directory / "signing.der").write_bytes(signing)
        public = _openssl(directory, "pkey", "-inform", "DER", "-in", "signing.der", "-pubout",
                          "-outform", "DER")
        seen = {public}
        for role in _USAGE:
            if role != "identity":
                _check(keys.env(role) == {"IDENTITY_PUBLIC_KEY": base64.b64encode(public).decode("ascii")})
            data = keys.archive(role)
            _check(all(value.encode() not in data for value in issuer.values()))
            with tarfile.open(fileobj=io.BytesIO(data)) as tar:
                _check(tar.getnames() == ["run/tls", *("run/tls/" + name for name in _FILES)])
                folder, *files = tar.getmembers()
                _check(folder.isdir() and folder.mode == 0o700)
                _check(all(item.uid == item.gid == 10001 for item in [folder, *files]))
                for item in files:
                    _check(item.isfile() and item.mode == 0o400)
                    (directory / Path(item.name).name).write_bytes(tar.extractfile(item).read())
            if not (directory / "root.pem").exists():
                (directory / "root.pem").write_bytes((directory / "ca.pem").read_bytes())
            _check((directory / "root.pem").read_bytes() == (directory / "ca.pem").read_bytes())
            _check((directory / "key.pem").read_bytes().startswith(b"-----BEGIN PRIVATE KEY-----"))
            leaf = _openssl(directory, "pkey", "-in", "key.pem", "-pubout", "-outform", "DER")
            _check(leaf not in seen)
            seen.add(leaf)
            _check(_openssl(directory, "x509", "-in", "cert.pem", "-pubkey", "-noout")
                   == _openssl(directory, "pkey", "-in", "key.pem", "-pubout"))
            names = _openssl(directory, "x509", "-in", "cert.pem", "-noout", "-ext", "subjectAltName")
            _check([line.strip() for line in names.decode("ascii").splitlines()[1:]]
                   == [f"DNS:{role}.pc.svc.cluster.local"])
            verify = ("verify", "-CAfile", "root.pem")
            for peer in _USAGE:
                _openssl(directory, *verify, "-verify_hostname", dns(peer), "cert.pem", reject=peer != role)
            _openssl(directory, *verify, "-verify_ip", "127.0.0.1", "cert.pem", reject=True)
            _openssl(directory, *verify, "-purpose", "sslserver", "cert.pem", reject=role == "gateway")
            _openssl(directory, *verify, "-purpose", "sslclient", "cert.pem", reject=role == "identity")
    print("PC credentials verified for four roles")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--self-test", action="store_true", required=True)
    parser.parse_args()
    _self_test()
