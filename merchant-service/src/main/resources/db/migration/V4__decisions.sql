ALTER TABLE merchant.application ADD UNIQUE(id,applicant,version,status);

CREATE TABLE merchant.decision (
    application uuid PRIMARY KEY,
    applicant uuid NOT NULL,
    version integer NOT NULL,
    reviewer uuid NOT NULL,
    request_id uuid NOT NULL UNIQUE,
    decision text NOT NULL CHECK (decision IN ('APPROVED','REJECTED')),
    reason text NOT NULL CHECK (length(reason)<=200 AND (decision='APPROVED' OR trim(reason)<>'')),
    decided_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (application,applicant),
    FOREIGN KEY (application,applicant,version,decision) REFERENCES merchant.application(id,applicant,version,status)
);
CREATE TABLE merchant.notification (
    application uuid PRIMARY KEY,
    recipient uuid NOT NULL,
    FOREIGN KEY (application,recipient) REFERENCES merchant.decision(application,applicant)
);
CREATE TABLE merchant.entitlement (
    business_id uuid NOT NULL REFERENCES merchant.business,
    code text NOT NULL REFERENCES merchant.category,
    application uuid NOT NULL REFERENCES merchant.decision,
    PRIMARY KEY (business_id,code)
);
GRANT UPDATE(status,reason) ON merchant.application TO merchant_app;
GRANT INSERT ON merchant.business,merchant.proprietor TO merchant_app;
GRANT SELECT,INSERT ON merchant.decision,merchant.notification,merchant.entitlement TO merchant_app;
