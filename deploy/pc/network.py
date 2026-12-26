"""Verify Helm policies against the PC manifest and render isolated lab prerequisites.

Apply the default List to a fresh pc namespace before starting any Pods.
Apply and delete the separate --seed List around the one-shot seed Jobs only.
Postgres and Jobs use the same app.kubernetes.io/name convention as the chart.
The merchant reviewer grant uses psql inside postgres, with no extra network client.
"""
import argparse
import json

from manifest import NAMESPACE, WORKLOADS

DATABASES = tuple(name for name, spec in WORKLOADS.items() if spec["db"])
MIGRATIONS = tuple(name + "-migrate" for name in DATABASES)
SEEDS = ("identity-seed", "trade-seed")


def selector(name):
    return {"matchLabels": {"app.kubernetes.io/name": name}}


def tcp(direction, peer, port):
    return {direction: [{"podSelector": selector(peer)}],
            "ports": [{"protocol": "TCP", "port": port}]}


def dns_rule():
    return {
        "to": [{
            "namespaceSelector": {"matchLabels": {"kubernetes.io/metadata.name": "kube-system"}},
            "podSelector": {"matchLabels": {"k8s-app": "kube-dns"}},
        }],
        "ports": [{"protocol": protocol, "port": 53} for protocol in ("UDP", "TCP")],
    }


def policy(name, target=None, **rules):
    return {
        "apiVersion": "networking.k8s.io/v1", "kind": "NetworkPolicy",
        "metadata": {"namespace": NAMESPACE, "name": name, "labels": {"app.kubernetes.io/name": name}},
        "spec": {"podSelector": selector(target) if target else {},
                 "policyTypes": ["Ingress", "Egress"], **rules},
    }


def workload_policy(name):
    incoming, outgoing = [], []
    for target, spec in WORKLOADS.items():
        for port, caller in spec["callers"].items():
            if caller == "browser":
                continue
            if name == target:
                incoming.append(tcp("from", caller, port))
            if name == caller:
                outgoing.append(tcp("to", target, port))
    if name in DATABASES + MIGRATIONS + SEEDS:
        outgoing.append(tcp("to", "postgres", 5432))
    rules = {}
    if incoming:
        rules["ingress"] = incoming
    if outgoing:
        rules["egress"] = [dns_rule(), *outgoing]
    return policy(name, name, **rules)


def check_network(name, docs):
    """Reject missing, extra and widened policies, including additions to allowed rules."""
    if name not in WORKLOADS and name not in MIGRATIONS:
        raise ValueError(f"Unexpected network role: {name}")
    policies = [doc for doc in docs if doc["kind"] == "NetworkPolicy"]
    if policies != [workload_policy(name)]:
        raise ValueError(f"NetworkPolicy mismatch: {name}")


def prerequisites(seed=False):
    if seed:
        yield policy("postgres-seed", "postgres", ingress=[tcp("from", src, 5432) for src in SEEDS])
        for name in SEEDS:
            yield workload_policy(name)
    else:
        yield policy("default-deny")
        yield policy("postgres", "postgres",
                     ingress=[tcp("from", src, 5432) for src in DATABASES + MIGRATIONS])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seed", action="store_true", help="Temporary additional policies only")
    args = parser.parse_args()
    print(json.dumps({"apiVersion": "v1", "kind": "List", "items": list(prerequisites(args.seed))}))
