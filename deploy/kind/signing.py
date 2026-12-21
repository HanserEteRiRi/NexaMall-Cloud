"""One runner, one trusted key. Only the disposable local registry gets signatures."""
from contextlib import contextmanager
import hashlib
import json
from pathlib import Path
import re
import secrets
import subprocess
import tempfile

from lab import SERVICES, require

VERSION = 'v2.6.1'
SOURCE = f'https://github.com/sigstore/cosign/releases/download/{VERSION}/cosign-linux-amd64'
SHA = '064954c5d8c7e3b28188eee5b1727b31c411550bc5fefd41aa672d3c761d103a'


def install(directory):
    exe = directory / 'cosign'
    subprocess.run(['curl', '-q', '-fsSL', '--proto', '=https', '--retry', '3',
                    '-o', exe, SOURCE], check=True, timeout=180)
    with exe.open('rb') as stream:
        digest = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            digest.update(chunk)
    require(digest.hexdigest() == SHA, 'Unexpected Cosign binary')
    exe.chmod(0o500)
    return exe


def claims(ref, service, commit, approved):
    match = re.fullmatch(r'127\.0\.0\.1:([1-9][0-9]{0,4})/nm/([a-z]+)@sha256:[0-9a-f]{64}', ref)
    require(match and int(match[1]) <= 65535 and service in SERVICES and match[2] == service,
            'Require local service image by digest')
    approved = approved.removeprefix('sha256:')
    require(re.fullmatch('[0-9a-f]{40}', commit) and re.fullmatch('[0-9a-f]{64}', approved),
            'Invalid commit or approved manifest digest')
    return dict(service=service, commit=commit, approved='sha256:' + approved)


def annotations(values):
    return [arg for key, value in values.items() for arg in ('-a', f'{key}={value}')]


class Signer:
    def __init__(self, directory):
        self.exe = install(directory)
        self.password = secrets.token_hex(32)
        self._run('generate-key-pair', '--output-key-prefix', 'trusted')
        self.info = dict(version=VERSION, binarySha256=SHA, publicKeySha256=self._fingerprint())

    def _fingerprint(self):
        return hashlib.sha256((self.exe.parent / 'trusted.pub').read_bytes()).hexdigest()

    def _run(self, command, *args, reject=None):
        # Exclude ambient COSIGN_REPOSITORY, Docker credentials and external proxies.
        env = dict(HOME=str(self.exe.parent), HTTP_PROXY='http://127.0.0.1:1',
                   HTTPS_PROXY='http://127.0.0.1:1', NO_PROXY='127.0.0.1')
        if command != 'verify':
            env['COSIGN_PASSWORD'] = self.password
        else:
            # v2.6 attempts TUF bootstrap even with --offline absent a local trust override.
            # No Rekor trust in this lab. Fail closed if a log key is ever requested.
            env['SIGSTORE_REKOR_PUBLIC_KEY'] = '/dev/null'
        p = subprocess.run([self.exe, command, *args], cwd=self.exe.parent, env=env,
                           stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=90)
        if reject:
            require(p.returncode and reject in p.stderr, f'Expected Cosign rejection: {reject}')
            return reject
        if p.returncode:
            detail = p.stderr[-800:] if command == 'verify' else 'redacted'
            raise RuntimeError(f'Cosign {command} failed: {detail}')
        return p.stdout

    def sign(self, ref, service, commit, approved):
        values = claims(ref, service, commit, approved)
        self._run('sign', '--key', 'trusted.key', '--yes', '--tlog-upload=false',
                  '--allow-http-registry', *annotations(values), ref)
        return self.verify(ref, service, commit, approved)

    def _check(self, ref, values, key='trusted.pub', reject=None):
        require(self._fingerprint() == self.info['publicKeySha256'], 'Lab public key changed')
        return self._run('verify', '--key', key, '--offline', '--insecure-ignore-tlog',
                         '--allow-http-registry', '--output=json', *annotations(values), ref,
                         reject=reject)

    def verify(self, ref, service, commit, approved):
        values = claims(ref, service, commit, approved)
        signatures = json.loads(self._check(ref, values))
        repo, digest = ref.split('@')
        require(any(s['critical']['image']['docker-manifest-digest'] == digest
                    and s['critical']['identity']['docker-reference'] == repo
                    and values.items() <= s['optional'].items() for s in signatures),
                'Signed payload mismatch')
        return dict(ref=ref, **values, **self.info)

    def unsigned(self, ref, service, commit, approved):
        return self._check(ref, claims(ref, service, commit, approved), reject='no signatures found')

    def negatives(self, ref, service, commit, approved):
        values = claims(ref, service, commit, approved)
        self.verify(ref, service, commit, approved)
        if not (self.exe.parent / 'other.pub').exists():
            self._run('generate-key-pair', '--output-key-prefix', 'other')
        reason = 'no matching signatures'
        results = dict(wrongKey=self._check(ref, values, 'other.pub', reject=reason))
        for field, original in values.items():
            altered = (next(name for name in SERVICES if name != service) if field == 'service'
                       else original[:-1] + ('1' if original.endswith('0') else '0'))
            results[field] = self._check(ref, {**values, field: altered}, reject=reason)
        return results


@contextmanager
def session():
    with tempfile.TemporaryDirectory(prefix='nm-sign-') as directory:
        yield Signer(Path(directory))
