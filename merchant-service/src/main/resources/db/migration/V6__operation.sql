ALTER TABLE merchant.shop
    ADD version integer NOT NULL DEFAULT 1 CHECK (version>0),
    ADD intent text NOT NULL DEFAULT 'OPEN' CHECK (intent IN ('OPEN','PAUSED')),
    ADD restriction text NOT NULL DEFAULT 'NONE' CHECK (restriction IN ('NONE','BUSINESS','RISK')),
    ADD closed boolean NOT NULL DEFAULT false;

CREATE TABLE merchant.shop_audit (
    shop_id uuid NOT NULL REFERENCES merchant.shop,
    version integer NOT NULL CHECK (version>1),
    actor uuid NOT NULL,
    domain text NOT NULL CHECK (domain IN ('MERCHANT','PLATFORM')),
    action text NOT NULL,
    reason text NOT NULL CHECK (length(trim(reason)) BETWEEN 1 AND 200),
    request_id uuid NOT NULL UNIQUE,
    occurred_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY(shop_id,version)
);
GRANT UPDATE(version,intent,restriction,closed) ON merchant.shop TO merchant_app;
GRANT SELECT,INSERT ON merchant.shop_audit TO merchant_app;

-- A terminal shop cannot be reopened even by a later update path that omits the CAS predicate.
CREATE FUNCTION merchant.guard_shop_state() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.closed OR NEW.version <> OLD.version + 1 THEN
        RAISE EXCEPTION 'invalid shop state transition' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_shop_state BEFORE UPDATE ON merchant.shop
    FOR EACH ROW EXECUTE FUNCTION merchant.guard_shop_state();
