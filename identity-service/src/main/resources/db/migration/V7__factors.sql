ALTER TABLE identity.account
 DROP CONSTRAINT account_check,
 ADD COLUMN totp bytea, ADD COLUMN pending bytea, ADD COLUMN pending_until timestamptz,
 ADD COLUMN last_step bigint NOT NULL DEFAULT -1,
 ADD COLUMN super_admin boolean NOT NULL DEFAULT false,
 ADD CONSTRAINT platform_state CHECK ((domain='PLATFORM' AND
 (status IN ('AWAITING_BINDING','DISABLED') OR (status='ACTIVE' AND totp IS NOT NULL)))
 OR (domain<>'PLATFORM' AND status<>'AWAITING_BINDING' AND NOT super_admin));
CREATE UNIQUE INDEX one_admin ON identity.account(super_admin) WHERE super_admin;
GRANT INSERT(super_admin), UPDATE(totp,pending,pending_until,last_step) ON identity.account TO identity_app;
ALTER TABLE identity.challenge DROP CONSTRAINT challenge_purpose_check,
 ADD CHECK(purpose IN ('ACTIVATE','RESET','INVITE'));
CREATE TABLE identity.step_up(
 secret bytea PRIMARY KEY, account_id uuid REFERENCES identity.account NOT NULL,
 version bigint NOT NULL, method text NOT NULL, expires timestamptz DEFAULT clock_timestamp()+interval '120 seconds');
GRANT SELECT,INSERT,DELETE ON identity.step_up TO identity_app;
CREATE TABLE identity.key_binding(singleton boolean PRIMARY KEY CHECK(singleton), fingerprint bytea NOT NULL);
GRANT SELECT,INSERT ON identity.key_binding TO identity_app;
