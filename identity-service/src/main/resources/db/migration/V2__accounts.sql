CREATE TABLE identity.account (
    id uuid PRIMARY KEY,
    domain text NOT NULL CHECK (domain IN ('BUYER','MERCHANT','PLATFORM')),
    delivery_email varchar(254) NOT NULL,
    email_key text GENERATED ALWAYS AS (lower(delivery_email COLLATE "C")) STORED,
    status text NOT NULL CHECK (status IN ('PENDING','ACTIVE','AWAITING_BINDING','DISABLED')),
    password_hash text,
    credential_version bigint NOT NULL DEFAULT 0 CHECK (credential_version >= 0),
    verified_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    CHECK (delivery_email <> '' AND delivery_email = btrim(delivery_email)),
    CHECK ((domain='PLATFORM' AND status IN ('AWAITING_BINDING','DISABLED'))
        OR (domain<>'PLATFORM' AND status<>'AWAITING_BINDING')),
    CHECK ((credential_version=0 AND password_hash IS NULL AND verified_at IS NULL AND status<>'ACTIVE')
        OR (credential_version>0 AND password_hash IS NOT NULL AND verified_at IS NOT NULL AND status<>'PENDING')),
    UNIQUE (domain, email_key),
    UNIQUE (id, domain)
);
ALTER TABLE identity.audit ADD FOREIGN KEY (account_id,domain) REFERENCES identity.account(id,domain);
GRANT SELECT, INSERT (id,domain,delivery_email,status) ON identity.account TO identity_app;
GRANT UPDATE (status) ON identity.account TO identity_app;
