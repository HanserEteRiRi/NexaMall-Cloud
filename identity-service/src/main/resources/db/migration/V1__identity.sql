CREATE SCHEMA identity;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA identity TO identity_app;

CREATE TABLE identity.audit (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL,
    domain text NOT NULL CHECK (domain IN ('BUYER','MERCHANT','PLATFORM')),
    account_id uuid,
    event text NOT NULL,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp()
);
GRANT INSERT ON identity.audit TO identity_app;
