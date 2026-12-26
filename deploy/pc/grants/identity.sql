REVOKE INSERT(super_admin) ON identity.account FROM identity_app;
GRANT CONNECT ON DATABASE identity TO identity_seed;
GRANT USAGE ON SCHEMA identity TO identity_seed;
GRANT INSERT(id,domain,delivery_email,status,password_hash,credential_version,verified_at,super_admin),
      SELECT(id,domain,delivery_email,status,super_admin) ON identity.account TO identity_seed;
GRANT INSERT(id,account_id,domain,purpose,digest,expires_at),
      SELECT(id,account_id,purpose,issued_at,state,expires_at), UPDATE(state)
      ON identity.challenge TO identity_seed;
GRANT INSERT, SELECT(account_id,event) ON identity.audit TO identity_seed;
