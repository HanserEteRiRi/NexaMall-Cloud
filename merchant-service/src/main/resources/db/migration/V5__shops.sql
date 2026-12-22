CREATE TABLE merchant.shop (
    id uuid PRIMARY KEY,
    business_id uuid NOT NULL REFERENCES merchant.business,
    name text NOT NULL CHECK (length(trim(name)) BETWEEN 1 AND 60),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(id,business_id),
    UNIQUE(business_id,name)
);
CREATE TABLE merchant.shop_category (
    shop_id uuid NOT NULL,
    business_id uuid NOT NULL,
    code text NOT NULL,
    PRIMARY KEY(shop_id,code),
    FOREIGN KEY(shop_id,business_id) REFERENCES merchant.shop(id,business_id),
    FOREIGN KEY(business_id,code) REFERENCES merchant.entitlement(business_id,code)
);
GRANT SELECT, INSERT(id,business_id,name) ON merchant.shop TO merchant_app;
GRANT SELECT, INSERT ON merchant.shop_category TO merchant_app;
