CREATE TABLE merchant.command (
    domain text NOT NULL CHECK (domain IN ('MERCHANT','PLATFORM')),
    subject uuid NOT NULL,
    operation text NOT NULL,
    command_key text NOT NULL CHECK (command_key ~ '^[A-Za-z0-9_-]{1,64}$'),
    fingerprint bytea NOT NULL CHECK (octet_length(fingerprint)=32),
    reply text NOT NULL,
    PRIMARY KEY (domain,subject,operation,command_key)
);
GRANT SELECT, INSERT ON merchant.command TO merchant_app;
CREATE INDEX material_owner ON merchant.material(owner_id,created_at);
