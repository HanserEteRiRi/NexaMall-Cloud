"""Fixed and CPU HPA trials on the same paid purchase, without the observability stack."""
import json
import time

from balance import upgrade
from identity import LOCKED, obj
import lab
from lab import APPS, ROOT, apply, get, k, require, run, wait_for
from migrate import REV, verify_images
from network import labels, CLIENT
import observe
import resident
import resource_metrics
import scenario
import scaling
import takeover

IMAGE = 'python:3.13.5-alpine3.22'


def launch(name):
    container = dict(name='load', image=IMAGE, imagePullPolicy='Never', securityContext=LOCKED,
                     command=['python', '-Bu', '/config/api_load.py'],
                     volumeMounts=[dict(name='config', mountPath='/config', readOnly=True)],
                     resources=dict(requests=dict(cpu='250m', memory='32Mi'), limits=dict(cpu='1', memory='96Mi')))
    spec = dict(serviceAccountName='verify', automountServiceAccountToken=False, enableServiceLinks=False,
                restartPolicy='Never', terminationGracePeriodSeconds=2, activeDeadlineSeconds=310,
                securityContext=dict(runAsUser=10001, runAsGroup=10001), containers=[container],
                volumes=[dict(name='config', configMap=dict(name='api-load'))])
    body = obj('Pod', name, APPS, spec=spec)
    body['metadata']['labels'] = labels(CLIENT)
    apply(body)


def receipt(report):
    summary = report['summary']
    seen = {}
    for point in report['timeline']:
        for name, pod in point['pods'].items():
            if pod['ready_ms'] is not None:
                seen.setdefault(name, dict(created_ms=pod['created_ms'], ready_ms=pod['ready_ms'],
                                           cold_ms=pod['ready_ms'] - pod['created_ms']))
    for pod, first in summary['first_ms'].items():
        require(pod in seen, 'Missing Pod readiness sample')
        seen[pod].update(first_ms=first, ready_to_first_ms=first - seen[pod]['ready_ms'])
    return seen


def trial(controlled, report):
    group = 'elastic' if controlled else 'fixed'
    name = 'api-load-' + group
    upgrade('trade', 'api.replicas=1', 'worker.replicas=1', 'api.reportInstance=true',
            'rollout=' + group, 'api.hpa=' + str(controlled).lower())
    k('-n', APPS, 'rollout', 'status', 'deployment/trade-api', '--timeout=120s')
    wait_for(lambda: any(p['metadata']['name'] in resource_metrics.cpu() for p in
                         get('pods', APPS, '-l', 'app=trade,role=api')['items']
                         if not p['metadata'].get('deletionTimestamp')), 'CPU signal not ready')
    points = report['timeline'] = []
    launch(name)
    try:
        end = time.monotonic() + 330
        while time.monotonic() < end:
            start = time.monotonic()
            row = scaling.sample('trade-api', 'app=trade,role=api', 'trade_api')
            row['cpu_millicores'] = resource_metrics.cpu()
            points.append(row)
            phase = get('pod/' + name)['status']['phase']
            print(group, phase, row['requested'], row['ready'], row['cpu_millicores'], row['db']['connections'],
                  flush=True)
            if phase in ('Succeeded', 'Failed'):
                break
            time.sleep(max(0, start + 5 - time.monotonic()))
        require(phase == 'Succeeded', 'Load failed: ' + phase)
        lines = [json.loads(line) for line in k('-n', APPS, 'logs', name).splitlines()]
        report['windows'], report['summary'] = lines[:-1], lines[-1]
        require(len(lines) == 55 and lines[-1]['kind'] == 'summary', 'Missing windows')
        report['pod_times'] = receipt(report)
        report['events'] = scaling.events('trade-api')
        if controlled:
            require(any(e['reason'] == 'SuccessfulRescale' for e in report['events']), 'No rescale event')
            require(len(lines[-1]['first_ms']) >= 2, 'New replica did not serve traffic')
        print(json.dumps(report['summary']), flush=True)
        scaling.check(points, controlled, 12 if controlled else 4)
        require(all(s['ok'] > 0 for s in lines[-1]['phases'].values()), 'No successful queries')
        scenario.verify()
    finally:
        k('-n', APPS, 'delete', 'pod/' + name, '--ignore-not-found', '--timeout=30s')


def main():
    lab.owned()
    lab.preflight()
    verify_images(nodes=True)
    require(lab.single_node(), 'Use the isolated Actions runner')
    run('docker', 'pull', IMAGE)
    lab.load_images(IMAGE)
    report = dict(revision=REV, fixed={}, elastic={},
                  client=run('docker', 'image', 'inspect', '--format', '{{index .RepoDigests 0}}', IMAGE))
    apply(obj('ConfigMap', 'api-load', APPS, data={'api_load.py': (ROOT / 'deploy/kind/api_load.py').read_text()}))
    upgrade('payment', 'worker.replicas=1')
    upgrade('trade', 'api.replicas=1', 'worker.replicas=1')
    takeover.audit_images()
    report["tools"] = resource_metrics.install()
    observe.seed()
    with resident.client() as post:
        observe.normal(post)
    try:
        trial(False, report['fixed'])
        trial(True, report['elastic'])
    finally:
        scaling.save('hpa', report)


if __name__ == '__main__':
    main()
