CREATE TABLE merchant.staff_audit (
    request_id uuid NOT NULL,
    actor uuid NOT NULL,
    business_id uuid NOT NULL REFERENCES merchant.business,
    action text NOT NULL,
    version int NOT NULL,
    result text NOT NULL DEFAULT 'APPLIED',
    shop_id uuid,
    employment_id uuid,
    role_id uuid,
    invitation_id uuid,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (shop_id,business_id) REFERENCES merchant.shop(id,business_id),
    FOREIGN KEY (business_id,employment_id) REFERENCES merchant.employment(business_id,id),
    FOREIGN KEY (business_id,role_id) REFERENCES merchant.staff_role(business_id,id)
);
CREATE INDEX staff_audit_business ON merchant.staff_audit(business_id,occurred_at);
GRANT INSERT, SELECT ON merchant.staff_audit TO merchant_app;
GRANT INSERT (id,business_id,name,shop_id), UPDATE (version) ON merchant.staff_role TO merchant_app;
GRANT INSERT ON merchant.role_revision TO merchant_app;

CREATE FUNCTION merchant.seed_templates(b uuid) RETURNS void
LANGUAGE sql SET search_path = pg_catalog AS $$
    WITH added AS (
        INSERT INTO merchant.staff_role (id,business_id,name,template)
        SELECT gen_random_uuid(),b,n,true FROM unnest(ARRAY['READER','OPERATOR','ADMIN']) AS t(n)
        RETURNING id,name)
    INSERT INTO merchant.role_revision(role_id,version,enabled,actions)
    SELECT id,1,true,CASE name
        WHEN 'READER' THEN ARRAY['VIEW']
        WHEN 'OPERATOR' THEN ARRAY['VIEW','PAUSE','RESUME']
        ELSE ARRAY['VIEW','PAUSE','RESUME','INVITE'] END FROM added;
$$;
REVOKE ALL ON FUNCTION merchant.seed_templates(uuid) FROM PUBLIC;
SELECT merchant.seed_templates(id) FROM merchant.business;
CREATE FUNCTION merchant.provision_roles() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
BEGIN
    PERFORM merchant.seed_templates(NEW.id);
    RETURN NEW;
END;
$$;
REVOKE ALL ON FUNCTION merchant.provision_roles() FROM PUBLIC;
CREATE TRIGGER provision_roles AFTER INSERT ON merchant.business
    FOR EACH ROW EXECUTE FUNCTION merchant.provision_roles();
CREATE FUNCTION merchant.role_guard() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.template OR NEW.version<>OLD.version+1 THEN
        RAISE EXCEPTION 'immutable template or invalid revision' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER role_guard BEFORE UPDATE ON merchant.staff_role
    FOR EACH ROW EXECUTE FUNCTION merchant.role_guard();
