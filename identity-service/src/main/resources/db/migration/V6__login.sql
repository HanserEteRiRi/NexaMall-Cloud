ALTER TABLE identity.account ADD COLUMN failures integer NOT NULL DEFAULT 0,
 ADD COLUMN blocked_until timestamptz;
GRANT UPDATE(failures,blocked_until) ON identity.account TO identity_app;

CREATE TABLE identity.login_code(
 id uuid PRIMARY KEY, account_id uuid NOT NULL REFERENCES identity.account,
 version bigint NOT NULL, encoded text NOT NULL, issued timestamptz DEFAULT clock_timestamp() NOT NULL,
 consumed boolean DEFAULT false NOT NULL, attempts int NOT NULL DEFAULT 0);
CREATE INDEX by_login ON identity.login_code(account_id,issued DESC);

CREATE TABLE identity.browser(
 id uuid PRIMARY KEY, secret bytea UNIQUE NOT NULL, account_id uuid NOT NULL REFERENCES identity.account,
 version bigint NOT NULL, method text NOT NULL, created timestamptz NOT NULL DEFAULT clock_timestamp(),
 seen timestamptz NOT NULL DEFAULT clock_timestamp(), revoked timestamptz);
CREATE INDEX by_account ON identity.browser(account_id);
GRANT SELECT, INSERT, UPDATE(consumed,attempts) ON identity.login_code TO identity_app;
GRANT SELECT, INSERT, UPDATE(seen,revoked) ON identity.browser TO identity_app;
