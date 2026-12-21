CREATE TABLE identity.challenge (
    id uuid PRIMARY KEY,
    account_id uuid NOT NULL,
    domain text NOT NULL,
    purpose text NOT NULL CHECK (purpose IN ('ACTIVATE','RESET')),
    digest bytea NOT NULL CHECK (octet_length(digest)=32),
    issued_at timestamptz NOT NULL DEFAULT statement_timestamp(),
    expires_at timestamptz NOT NULL,
    state text NOT NULL DEFAULT 'ISSUED'
        CHECK (state IN ('ISSUED','REPLACED','FAILED','EXPIRED','EXHAUSTED','USED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 5),
    consumed_at timestamptz,
    CHECK ((state='USED') = (consumed_at IS NOT NULL)),
    CHECK (expires_at > issued_at),
    FOREIGN KEY (account_id, domain) REFERENCES identity.account(id,domain)
);
CREATE UNIQUE INDEX one_issued ON identity.challenge(account_id,purpose) WHERE state='ISSUED';
CREATE INDEX recent_issue ON identity.challenge(account_id,purpose,issued_at DESC);
GRANT SELECT, INSERT, UPDATE(state,attempts,consumed_at) ON identity.challenge TO identity_app;
