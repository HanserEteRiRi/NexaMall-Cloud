ALTER TABLE identity.browser ADD COLUMN label varchar(32) NOT NULL DEFAULT 'PC';
GRANT UPDATE(label) ON identity.browser TO identity_app;

-- Runs in the account transaction, including administrative disablement.
CREATE FUNCTION identity.revoke_old() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE identity.browser SET revoked=clock_timestamp()
      WHERE account_id=NEW.id AND revoked IS NULL;
    DELETE FROM identity.step_up WHERE account_id=NEW.id;
    UPDATE identity.login_code SET consumed=true WHERE account_id=NEW.id AND NOT consumed;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_revoked AFTER UPDATE OF status,credential_version ON identity.account
FOR EACH ROW WHEN (NEW.status='DISABLED' OR NEW.credential_version<>OLD.credential_version)
EXECUTE FUNCTION identity.revoke_old();
