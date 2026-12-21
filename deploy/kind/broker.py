"""Single-node KRaft with persistent metadata, event logs and consumer offsets."""
import json
import re

from identity import BROKER, LOCKED, obj
from lab import INFRA, apply, get, k, owned, require

IMAGE = 'apache/kafka:4.2.2'
TOPICS = ('trade.awaiting-payment.v1', 'payment.results.v1')
PROPERTIES = f"""node.id=1
process.roles=broker,controller
listeners=PLAINTEXT://:9092,CONTROLLER://127.0.0.1:9093
advertised.listeners=PLAINTEXT://{BROKER}
controller.listener.names=CONTROLLER
controller.quorum.voters=1@127.0.0.1:9093
listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
inter.broker.listener.name=PLAINTEXT
offsets.topic.replication.factor=1
group.initial.rebalance.delay.ms=0
auto.create.topics.enable=false
log.dirs=/data/kraft
"""
# Bypass the image's configuration writer to keep the root filesystem read-only.
START = """
cd /opt/kafka/bin
config=/settings/server.properties
if [ ! -s /data/kraft/meta.properties ]; then
    if [ -d /data/kraft ] && [ -n "$(ls -A /data/kraft)" ]; then
        echo 'Missing KRaft metadata on nonempty volume' >&2
        exit 1
    fi
    ./kafka-storage.sh format -t "$(./kafka-storage.sh random-uuid)" -c "$config"
fi
exec ./kafka-server-start.sh "$config"
"""


def template(name, script, heap, memory):
    container = dict(name=name, image=IMAGE, imagePullPolicy='Never', securityContext=LOCKED,
                     command=['/bin/sh', '-ec', script],
                     env=[dict(name='KAFKA_HEAP_OPTS', value=f'-Xms128m -Xmx{heap}m'),
                          dict(name='LOG_DIR', value='/tmp/logs')],
                     resources=dict(requests=dict(cpu='100m', memory=f'{heap}Mi'),
                                    limits=dict(memory=f'{memory}Mi')),
                     volumeMounts=[dict(name='tmp', mountPath='/tmp')])
    spec = dict(serviceAccountName=name, automountServiceAccountToken=False,
                securityContext=dict(runAsUser=1000, runAsGroup=1000, fsGroup=1000),
                volumes=[dict(name='tmp', emptyDir={})], containers=[container])
    return dict(metadata=dict(labels=dict(app=name)), spec=spec)


def broker(node=None):
    pod = template('kafka', START, 512, 1024)
    spec = pod['spec']
    if node:
        pod['spec']['nodeSelector'] = {'kubernetes.io/hostname': node}
    spec['volumes'].append(dict(name='settings', configMap=dict(name='kafka')))
    container = spec['containers'][0]
    container['volumeMounts'].extend([dict(name='data', mountPath='/data'),
                                    dict(name='settings', mountPath='/settings', readOnly=True)])
    for probe, failures in [('startupProbe', 60), ('readinessProbe', 3), ('livenessProbe', 10)]:
        container[probe] = dict(tcpSocket=dict(port=9092), periodSeconds=3,
                                failureThreshold=failures)
    claim = dict(metadata=dict(name='data'), spec=dict(accessModes=['ReadWriteOnce'],
                 storageClassName='standard', resources=dict(requests=dict(storage='2Gi'))))
    labels = dict(app='kafka')
    apply(obj('ConfigMap', 'kafka', INFRA, data={'server.properties': PROPERTIES}),
          obj('Service', 'kafka', INFRA, spec=dict(clusterIP='None', selector=labels,
              ports=[dict(name='client', port=9092)])),
          obj('StatefulSet', 'kafka', INFRA, 'apps/v1', spec=dict(serviceName='kafka',
              replicas=1, selector=dict(matchLabels=labels), template=pod,
              volumeClaimTemplates=[claim])))
    k('-n', INFRA, 'rollout', 'status', 'sts/kafka', '--timeout=210s')
    pvc = get('pvc/data-kafka-0', INFRA)
    pod = get('pod/kafka-0', INFRA)
    print('kafka', pod['metadata']['uid'], pod['spec']['nodeName'],
          pvc['metadata']['uid'], pvc['spec']['storageClassName'], pvc['spec']['volumeName'])


def topics():
    cli = f'/opt/kafka/bin/kafka-topics.sh --bootstrap-server {BROKER}'
    script = '\n'.join([f'{cli} --create --if-not-exists --topic {topic} '
                        '--partitions 3 --replication-factor 1' for topic in TOPICS]
                       + [f'{cli} --describe --exclude-internal'])
    pod = template('topics', script, 256, 512)
    pod['spec']['restartPolicy'] = 'Never'
    # Always run a fresh check, even if a previous initialization succeeded.
    job = dict(apiVersion='batch/v1', kind='Job',
               metadata=dict(generateName='topics-', namespace=INFRA),
               spec=dict(template=pod, backoffLimit=0, activeDeadlineSeconds=150))
    name = k('-n', INFRA, 'create', '-f', '-', '-o', 'name', data=json.dumps(job))
    print(name, flush=True)
    try:
        k('-n', INFRA, 'wait', '--for=condition=complete', name, '--timeout=170s')
    finally:
        output = k('-n', INFRA, 'logs', name)
        print(output)
    for topic in TOPICS:
        require(re.search(r'Topic:\s+' + re.escape(topic) +
                          r'\s+.*PartitionCount:\s+3\s+ReplicationFactor:\s+1\b', output),
                'Unexpected topic configuration: ' + topic)


if __name__ == '__main__':
    owned()
    broker()
    topics()
