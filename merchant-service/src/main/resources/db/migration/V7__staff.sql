-- Every stint gets a fresh ID. The old grant rows remain for audit only.
CREATE TABLE merchant.employment (
    id uuid PRIMARY KEY,
    business_id uuid NOT NULL REFERENCES merchant.business,
    issuer text NOT NULL DEFAULT 'http://127.0.0.1:9081' CHECK (issuer='http://127.0.0.1:9081'),
    domain text NOT NULL DEFAULT 'MERCHANT' CHECK (domain='MERCHANT'),
    subject uuid NOT NULL,
    generation int NOT NULL CHECK (generation>0),
    joined_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    ended_at timestamptz,
    UNIQUE (business_id,id),
    UNIQUE (business_id,subject,generation)
);
CREATE UNIQUE INDEX active_employment ON merchant.employment(business_id,subject) WHERE ended_at IS NULL;

CREATE TABLE merchant.staff_role (
    id uuid PRIMARY KEY,
    business_id uuid NOT NULL REFERENCES merchant.business,
    shop_id uuid,
    scope_id uuid GENERATED ALWAYS AS (coalesce(shop_id,business_id)) STORED,
    name text NOT NULL CHECK (length(trim(name)) BETWEEN 1 AND 60),
    template boolean NOT NULL DEFAULT false,
    version int NOT NULL DEFAULT 1,
    UNIQUE (business_id,id),
    UNIQUE (business_id,id,scope_id),
    UNIQUE (business_id,name),
    FOREIGN KEY (shop_id,business_id) REFERENCES merchant.shop(id,business_id),
    CHECK (shop_id IS NULL OR shop_id<>business_id)
);
CREATE TABLE merchant.role_revision (
    role_id uuid NOT NULL REFERENCES merchant.staff_role,
    version int NOT NULL CHECK (version>0),
    enabled boolean NOT NULL,
    actions text[] NOT NULL CHECK ('VIEW'=ANY(actions) AND
        actions <@ ARRAY['VIEW','PAUSE','RESUME','INVITE'] AND array_position(actions,NULL) IS NULL),
    PRIMARY KEY (role_id,version)
);
ALTER TABLE merchant.staff_role ADD FOREIGN KEY (id,version)
    REFERENCES merchant.role_revision DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE merchant.shop_grant (
    id uuid PRIMARY KEY,
    business_id uuid NOT NULL,
    employment_id uuid NOT NULL,
    shop_id uuid NOT NULL,
    role_id uuid NOT NULL,
    scope_id uuid NOT NULL CHECK (scope_id IN (shop_id,business_id)),
    granted_version int NOT NULL,
    granted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    revoked_at timestamptz,
    FOREIGN KEY (business_id,employment_id) REFERENCES merchant.employment(business_id,id),
    FOREIGN KEY (shop_id,business_id) REFERENCES merchant.shop(id,business_id),
    FOREIGN KEY (business_id,role_id,scope_id) REFERENCES merchant.staff_role(business_id,id,scope_id),
    FOREIGN KEY (role_id,granted_version) REFERENCES merchant.role_revision
);
CREATE UNIQUE INDEX active_shop_role ON merchant.shop_grant(employment_id,shop_id,role_id)
    WHERE revoked_at IS NULL;

CREATE VIEW merchant.active_action AS
SELECT e.business_id,e.subject,e.id AS employment_id,g.shop_id,g.role_id,r.version,unnest(v.actions) AS action
FROM merchant.employment e JOIN merchant.shop_grant g ON g.employment_id=e.id
JOIN merchant.staff_role r ON r.id=g.role_id JOIN merchant.role_revision v ON (v.role_id,v.version)=(r.id,r.version)
WHERE e.ended_at IS NULL AND g.revoked_at IS NULL AND v.enabled;
GRANT SELECT ON merchant.employment,merchant.staff_role,merchant.role_revision,
    merchant.shop_grant,merchant.active_action TO merchant_app;
