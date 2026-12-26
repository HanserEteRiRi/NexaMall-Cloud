GRANT UPDATE(ended_at) ON merchant.employment TO merchant_app;
GRANT UPDATE(revoked_at) ON merchant.shop_grant TO merchant_app;
CREATE INDEX employment_subject ON merchant.employment(subject,business_id) WHERE ended_at IS NULL;
CREATE INDEX invite_members ON merchant.invitation(accepted_by) WHERE accepted_by IS NOT NULL;
