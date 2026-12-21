"""Serial delivery gates for a clean checkout. No image publication or signing here."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'scripts'))
from scan import SERVICES, assess, bom, read, require
sys.path.pop(0)

SCENARIOS = {
    'm3': 'M3 Compose verified two purchases',
    'm4': 'M4.5 verified pending=1 awaiting=3 reserved=6 unaffected=9/0',
    'single': 'net=12000 A=READY B=REFUNDED',
    'both': 'refunded=19500 lines=3 units=4 net=0',
}
SUPPLY = ('java.json', 'gate.json', *(s + '.cdx.json' for s in SERVICES),
          *(s + '-scan.json' for s in ('java', *SERVICES)))
FILES = (*SUPPLY, 'runtime.json', 'tests.json', 'coverage.json',
         *(s + '.txt' for s in SCENARIOS), *(s + '.json' for s in SERVICES))


def checksums(output):
    result = {}
    for name in FILES:
        path = output / name
        require(path.is_file() and not path.is_symlink(), 'Missing evidence: ' + name)
        result[name] = 'sha256:' + hashlib.sha256(path.read_bytes()).hexdigest()
    return result


def findings(output, images, revision):
    """Recompute the existing blocking policy. Prioritize findings present at runtime."""
    gate = read(output / 'gate.json')
    require(gate['status'] == 'passed', 'Scan failed')
    project, parts = bom(output / 'java.json')
    require(project['name'] == 'nexamall', 'Unexpected Java project')
    high = {}
    for name in (*SERVICES, 'java'):
        result = read(output / (name + '-scan.json'))
        summary = assess(result, name != 'java')
        require(not summary['blocking'] and all(gate[name][k] == v for k, v in summary.items()),
                'Blocked or inconsistent scan: ' + name)
        if name != 'java':
            image_id = images[name]['id']
            component, deps = bom(output / (name + '.cdx.json'))
            props = {p['name']: p['value'] for p in component['properties']}
            require(result['Metadata']['ImageID'] == gate[name]['image_id'] ==
                    props['aquasecurity:trivy:ImageID'] == image_id and
                    props['aquasecurity:trivy:Labels:org.opencontainers.image.revision'] ==
                    gate[name]['revision'] == revision and
                    deps.get(name + '-service') == parts.get(name + '-service') == project['version'] and
                    deps['spring-boot'] == parts['spring-boot'] and deps.get('libc6'),
                    'Scan or SBOM mismatch: ' + name)
        for section in result['Results']:
            for v in section.get('Vulnerabilities', []):
                if v['Severity'] == 'HIGH' and v.get('FixedVersion', '').strip():
                    key = (v['VulnerabilityID'], v['PkgName'], v['InstalledVersion'], v['FixedVersion'])
                    high.setdefault(key, set()).add(name)
    return [dict(vulnerability=v, component=c, installed=i, fixed=f, sources=sorted(sources),
                 priority='P2' if sources == {'java'} else 'P1')
            for (v, c, i, f), sources in sorted(high.items())]


def verify(report: dict, revision: str, output: Path):
    """Recheck an approved report against the archived files, without consulting tags."""
    try:
        require(re.fullmatch('[0-9a-f]{40}', revision) and report['revision'] == revision, 'Wrong revision')
        require(report['checksums'] == checksums(output), 'Evidence changed')
        images = report['images']
        require(set(images) == set(SERVICES) and len({im['id'] for im in images.values()}) == 4,
                'Incomplete or duplicated images')
        runtime = read(output / 'runtime.json')
        require(runtime['tag'] == revision, 'Wrong runtime revision')
        coverage = read(output / 'coverage.json')
        for name in SERVICES:
            image = read(output / (name + '.json'))
            require(all(images[name][k] == v for k, v in image.items()) and
                    image['revision'] == revision and image['dirty'] is False and
                    image['name'] == f'nexamall/{name}:{revision}' and
                    re.fullmatch('sha256:[a-f0-9]{64}', image['id']) and image['platform'] == 'linux/amd64' and
                    len(image['bases']) == 2 and all(re.fullmatch(r'.+@sha256:[a-f0-9]{64}', b)
                                                     for b in image['bases']), 'Image mismatch: ' + name)
            service = runtime['services'][name]
            require(service['image_id'] == image['id'] and service['uid'] == 10001 and service['pid1'] == 'java'
                    and service['mounts'] == [] and service['sigterm_exit'] == 143, 'Runtime mismatch: ' + name)
            require(coverage[name]['child_lines'] > 0, 'Missing child coverage: ' + name)
        tests = read(output / 'tests.json')
        require(tests == report['tests'] and tests['revision'] == revision and tests['java'] >= 69 and
                tests['python'] >= 55 and tests['quality'] == tests['inspection'] == 'passed' and
                tests['compose'] == dict.fromkeys(SCENARIOS, 'passed'), 'Test gate failed')
        for scenario, marker in SCENARIOS.items():
            text = (output / (scenario + '.txt')).read_text(encoding='utf-8')
            expected = SERVICES if scenario in ('single', 'both') else ('inventory', 'trade')
            require(marker in text and 'host JARs=0' in text and
                    all(f"Image {s} id={images[s]['id']} mounts=0" in text for s in expected),
                    'Compose mismatch: ' + scenario)
        require(findings(output, images, revision) == report['fixable_high'], 'HIGH findings changed')
    except (OSError, KeyError, TypeError, AttributeError) as exc:
        raise ValueError('Invalid delivery evidence') from exc


def clean(root, revision):
    def git(*args):
        return subprocess.check_output(['git', *args], text=True, cwd=root).strip()

    require(re.fullmatch('[0-9a-f]{40}', revision) and git('rev-parse', 'HEAD') == revision and
            not git('status', '--porcelain', '--untracked-files=all'), 'Wrong or dirty checkout')


def build(root: Path, revision: str, output: Path) -> dict:
    clean(root, revision)
    require(not output.resolve().is_relative_to((root / 'target').resolve()), 'Maven clean removes target')
    output.mkdir(exist_ok=True, parents=True)
    require(not any((output / f).exists() for f in FILES), 'Use a fresh evidence directory')
    env = dict(os.environ, NEXAMALL_TAG=revision)

    def run(*args, capture=False):
        print('+', *args, flush=True)
        if not capture:
            subprocess.run(args, check=True, cwd=root, env=env)
            return
        result = subprocess.run(args, cwd=root, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                text=True, errors='replace')
        print(result.stdout, flush=True)
        result.check_returncode()
        return result.stdout

    py = sys.executable
    versions = dict(python=sys.version.split()[0], maven=run('./mvnw', '-v', capture=True).splitlines()[:1],
                    docker=run('docker', 'version', '--format', '{{.Server.Version}}', capture=True).strip(),
                    buildx=run('docker', 'buildx', 'version', capture=True).strip(),
                    compose=run('docker', 'compose', 'version', capture=True).strip())
    units = run(py, '-m', 'unittest', 'discover', '-s', 'deploy/kind', capture=True)
    run(py, 'scripts/check_boundaries.py')
    clean(root, revision)
    run('./mvnw', '-B', '-ntp', '-Pcoverage', 'clean', 'verify')
    baseline = run(py, 'scripts/check_tests.py', capture=True)
    run(py, 'scripts/coverage.py')
    shutil.copyfile(root / 'trade-service/target/coverage-report/summary.json', output / 'coverage.json')
    clean(root, revision)
    run('./mvnw', '-B', '-ntp', '-Psbom', '-DskipTests', 'package')
    images = {}
    for name in SERVICES:
        clean(root, revision)
        run(py, 'scripts/build_images.py', '--service', name)
        path = output / (name + '.json')
        shutil.copyfile(root / 'target/images' / path.name, path)
        images[name] = read(path)
    run(py, 'scripts/inspect_images.py')
    run(py, 'scripts/measure_images.py')
    shutil.copyfile(root / 'target/image-runtime.json', output / 'runtime.json')
    # scan.py performs its self-test on each invocation. Keep partial reports on failure.
    try:
        run(py, 'scripts/scan.py')
    finally:
        for name in SUPPLY:
            path = root / 'target/supply' / name
            if path.is_file():
                shutil.copyfile(path, output / name)
    high = findings(output, images, revision)
    for scenario in SCENARIOS:
        lines = run(py, 'scripts/verify_images.py', scenario, capture=True).splitlines()
        evidence = [line for line in lines if re.match(r'^(Image |Isolated Compose|M[345][. ])', line)]
        (output / (scenario + '.txt')).write_text('\n'.join(evidence) + '\n', encoding='utf-8')
    clean(root, revision)
    tests = dict(revision=revision, java=62 + int(re.search(r'additional tests (\d+)', baseline)[1]),
                 python=int(re.search(r'Ran (\d+) tests', units)[1]), quality='passed', inspection='passed',
                 compose=dict.fromkeys(SCENARIOS, 'passed'))
    (output / 'tests.json').write_text(json.dumps(tests, indent=2), encoding='utf-8')
    report = dict(revision=revision, images=images, tools=versions, tests=tests,
                  checksums=checksums(output), fixable_high=high)
    verify(report, revision, output)
    return report
