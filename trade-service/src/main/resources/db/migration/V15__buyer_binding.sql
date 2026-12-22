-- Keep identity bindings outside schema-wide grants to the trade application.
-- Only controlled provisioning may populate this table, including for old purchases.
CREATE SCHEMA trade_access;
REVOKE ALL ON SCHEMA trade_access FROM PUBLIC;

CREATE TABLE trade_access.buyer_binding (
    issuer TEXT NOT NULL CHECK (issuer = 'http://127.0.0.1:9081'),
    domain TEXT NOT NULL CHECK (domain = 'BUYER'),
    subject UUID NOT NULL,
    buyer_id BIGINT NOT NULL UNIQUE CHECK (buyer_id > 0),
    PRIMARY KEY (issuer, domain, subject)
);
REVOKE ALL ON trade_access.buyer_binding FROM PUBLIC;
