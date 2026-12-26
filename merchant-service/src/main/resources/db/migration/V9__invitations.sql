CREATE TABLE merchant.invitation (
    id uuid PRIMARY KEY,
    business_id uuid NOT NULL REFERENCES merchant.business,
    inviter uuid NOT NULL,
    delegated_by uuid,
    recipient text NOT NULL,
    digest bytea NOT NULL UNIQUE CHECK (octet_length(digest)=32),
    version int NOT NULL DEFAULT 1,
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','REVOKED','ACCEPTED')),
    expires_at timestamptz NOT NULL DEFAULT clock_timestamp()+interval '24 hours',
    accepted_by uuid,
    UNIQUE (business_id,id),
    FOREIGN KEY (business_id,delegated_by) REFERENCES merchant.employment(business_id,id),
    FOREIGN KEY (business_id,accepted_by) REFERENCES merchant.employment(business_id,id),
    CHECK ((status='ACCEPTED')=(accepted_by IS NOT NULL))
);
CREATE INDEX pending_recipient ON merchant.invitation(business_id,recipient) WHERE status='PENDING';
CREATE TABLE merchant.invite_role (
    business_id uuid NOT NULL,
    invitation_id uuid NOT NULL,
    shop_id uuid NOT NULL,
    role_id uuid NOT NULL,
    scope_id uuid NOT NULL CHECK (scope_id IN (shop_id,business_id)),
    role_version int NOT NULL,
    PRIMARY KEY(invitation_id,shop_id,role_id),
    FOREIGN KEY (business_id,invitation_id) REFERENCES merchant.invitation(business_id,id),
    FOREIGN KEY (shop_id,business_id) REFERENCES merchant.shop(id,business_id),
    FOREIGN KEY (business_id,role_id,scope_id) REFERENCES merchant.staff_role(business_id,id,scope_id),
    FOREIGN KEY (role_id,role_version) REFERENCES merchant.role_revision
);
ALTER TABLE merchant.staff_audit ADD FOREIGN KEY(business_id,invitation_id)
    REFERENCES merchant.invitation(business_id,id);
GRANT SELECT,INSERT,UPDATE(version,digest,expires_at,status,accepted_by) ON merchant.invitation TO merchant_app;
GRANT SELECT,INSERT ON merchant.invite_role TO merchant_app;
