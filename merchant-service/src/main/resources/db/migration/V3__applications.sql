CREATE TABLE merchant.application (
    id uuid PRIMARY KEY,
    applicant uuid NOT NULL,
    issuer text NOT NULL DEFAULT 'http://127.0.0.1:9081' CHECK (issuer='http://127.0.0.1:9081'),
    domain text NOT NULL DEFAULT 'MERCHANT' CHECK (domain='MERCHANT'),
    version integer NOT NULL CHECK (version > 0),
    purpose text NOT NULL CHECK (purpose IN ('ONBOARD','EXTEND')),
    legal_name text NOT NULL CHECK (length(trim(legal_name)) BETWEEN 1 AND 100),
    contact text NOT NULL CHECK (length(trim(contact)) BETWEEN 1 AND 100),
    submitted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','REJECTED','APPROVED')),
    reason text,
    CHECK (status <> 'REJECTED' OR (reason IS NOT NULL AND length(trim(reason)) BETWEEN 1 AND 200)),
    UNIQUE(applicant,version),
    UNIQUE(id,applicant)
);
CREATE UNIQUE INDEX one_pending ON merchant.application(applicant) WHERE status='PENDING';
CREATE UNIQUE INDEX one_onboarding ON merchant.application(applicant) WHERE purpose='ONBOARD' AND status='APPROVED';
CREATE UNIQUE INDEX unique_legal_name ON merchant.business(lower(legal_name));
CREATE TABLE merchant.application_category (
    application uuid NOT NULL REFERENCES merchant.application,
    code text NOT NULL REFERENCES merchant.category,
    PRIMARY KEY(application,code)
);
CREATE TABLE merchant.application_material (
    application uuid NOT NULL,
    applicant uuid NOT NULL,
    material uuid NOT NULL,
    PRIMARY KEY(application,material),
    FOREIGN KEY(application,applicant) REFERENCES merchant.application(id,applicant),
    FOREIGN KEY(applicant,material) REFERENCES merchant.material(owner_id,id)
);
GRANT SELECT, INSERT (id,applicant,version,purpose,legal_name,contact) ON merchant.application TO merchant_app;
GRANT SELECT, INSERT ON merchant.application_category, merchant.application_material TO merchant_app;
