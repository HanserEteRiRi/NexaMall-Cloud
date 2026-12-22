CREATE SCHEMA merchant;
REVOKE CREATE ON SCHEMA public FROM PUBLIC;
GRANT USAGE ON SCHEMA merchant TO merchant_app;

CREATE TABLE merchant.category (code text PRIMARY KEY);
INSERT INTO merchant.category VALUES ('COMPUTER'),('DIGITAL'),('FOOD');

-- Only the provisioning role can designate reviewers.
CREATE TABLE merchant.reviewer (
    subject uuid PRIMARY KEY,
    issuer text NOT NULL DEFAULT 'http://127.0.0.1:9081' CHECK (issuer='http://127.0.0.1:9081'),
    domain text NOT NULL DEFAULT 'PLATFORM' CHECK (domain='PLATFORM')
);

CREATE TABLE merchant.material (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL,
    content bytea NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 4096),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (owner_id,id)
);

CREATE TABLE merchant.business (
    id uuid PRIMARY KEY,
    legal_name text NOT NULL UNIQUE CHECK (length(trim(legal_name)) BETWEEN 1 AND 100)
);

CREATE TABLE merchant.proprietor (
    business_id uuid PRIMARY KEY REFERENCES merchant.business,
    issuer text NOT NULL CHECK (issuer='http://127.0.0.1:9081'),
    domain text NOT NULL CHECK (domain='MERCHANT'),
    subject uuid NOT NULL,
    UNIQUE (issuer,domain,subject)
);

GRANT SELECT ON merchant.category, merchant.reviewer, merchant.business, merchant.proprietor TO merchant_app;
GRANT SELECT, INSERT (id,owner_id,content) ON merchant.material TO merchant_app;
