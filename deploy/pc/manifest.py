"""Fixed isolated PC profile for image tests and Helm. Local JVM defaults stay untouched.

Only service listeners appear in ports. The synthetic inbox at 127.0.0.1:9600
is private to each of identity and merchant. Credentials and key material are
injected separately. CPU limits are millicores and memory limits are MiB.
"""

NAMESPACE = "pc"
COMPOSE_ONLY = ("inventory", "payment", "channel")
ISSUER = "http://127.0.0.1:9081"
GATEWAY = "http://127.0.0.1:9080"
_PC_PORTS = {"buyer-pc": 9101, "merchant-pc": 9102, "platform-pc": 9103}
CALLBACKS = {name: f"http://127.0.0.1:{port}/callback" for name, port in _PC_PORTS.items()}


def dns(role):
    return f"{role}.{NAMESPACE}.svc.cluster.local"


def _service(name, callers, user=None, **settings):
    env = dict(NM_PC_NETWORK="isolated", NM_TLS_DIR="/run/tls", **settings)
    if user:
        env.update(SPRING_DATASOURCE_URL=f"jdbc:postgresql://{dns('postgres')}:5432/{name}",
                   SPRING_DATASOURCE_USERNAME=user)
    return dict(image=name, ports=list(callers), callers=callers, dns=dns(name),
                db=name if user else None, env=env, cpu=1000, memory=512)


def _profile():
    yield "identity", _service(
        "identity", {9081: "browser", 9441: "gateway", 9442: "trade", 9443: "merchant"},
        "identity_app", IDENTITY_MODE="serve", IDENTITY_PORT="9081", NM_STATUS_PORT="9441",
        NM_GRPC_PORT="9442", NM_MERCHANT_GRPC_PORT="9443", IDENTITY_MAIL_PORT="9600",
        NM_ACCOUNT_DIST="/pages/account")
    yield "gateway", _service(
        "gateway", {9080: "browser"}, GATEWAY_PORT="9080", IDENTITY_PORT="9441",
        ORDER_PORT="9445", MERCHANT_PORT="9444")
    yield "merchant", _service(
        "merchant", {9444: "gateway"}, "merchant_app", MERCHANT_MODE="serve",
        MERCHANT_PORT="9444", NM_MERCHANT_GRPC_PORT="9443", MERCHANT_MAIL_PORT="9600")
    yield "trade", _service(
        "trade", {9445: "gateway"}, "trade_reader", TRADE_ROLE="orders",
        ORDER_PORT="9445", NM_GRPC_PORT="9442")
    for name, port in _PC_PORTS.items():
        yield name, dict(image="pc", ports=[port], callers={port: "browser"}, dns=dns(name),
                         db=None, env={"PC_AREA": name.removesuffix("-pc"), "NM_PC_NETWORK": "isolated"}, cpu=250, memory=128)


_entries = list(_profile())
WORKLOADS = dict(_entries)


def validate(workloads=WORKLOADS):
    """Require the complete pinned profile. Accept pairs to catch duplicates before dict conversion."""
    entries = workloads.items() if isinstance(workloads, dict) else workloads
    expected = dict(_profile())
    seen = set()
    ports = set()
    for name, spec in entries:
        if name in seen or name not in expected:
            raise ValueError(f"Duplicate or unexpected workload: {name}")
        seen.add(name)
        if not isinstance(spec, dict) or spec.keys() != expected[name].keys():
            raise ValueError(f"Invalid workload fields: {name}")
        for field, value in expected[name].items():
            if type(spec[field]) is not type(value) or spec[field] != value:
                raise ValueError(f"Invalid {name}.{field}")
        for port in spec["ports"]:
            if type(port) is not int or port in ports:
                raise ValueError(f"Invalid or conflicting listener: {name}")
            ports.add(port)
    if seen != expected.keys():
        raise ValueError(f"Missing workloads: {sorted(expected.keys() - seen)}")


validate(_entries)
