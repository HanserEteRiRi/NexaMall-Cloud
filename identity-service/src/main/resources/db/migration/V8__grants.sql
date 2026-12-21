CREATE TABLE identity.grant_code(
 id text PRIMARY KEY, selector bytea UNIQUE NOT NULL, browser uuid NOT NULL REFERENCES identity.browser,
 client text NOT NULL REFERENCES identity.client, nonce text NOT NULL, challenge text NOT NULL,
 issued timestamptz NOT NULL, expires timestamptz NOT NULL, redeemed timestamptz, access_digest bytea UNIQUE);
GRANT SELECT,INSERT,UPDATE(redeemed,access_digest) ON identity.grant_code TO identity_app;
