ALTER TABLE merchant.shop_grant ADD COLUMN invitation_id uuid,
    ADD FOREIGN KEY (business_id,invitation_id) REFERENCES merchant.invitation(business_id,id);
GRANT INSERT (id,business_id,subject,generation) ON merchant.employment TO merchant_app;
GRANT INSERT (id,business_id,employment_id,shop_id,role_id,scope_id,granted_version,invitation_id)
    ON merchant.shop_grant TO merchant_app;
