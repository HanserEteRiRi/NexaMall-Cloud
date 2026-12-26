GRANT CONNECT ON DATABASE merchant TO merchant_seed;
GRANT USAGE ON SCHEMA merchant TO merchant_seed;
GRANT INSERT(subject), SELECT(subject,domain,issuer) ON merchant.reviewer TO merchant_seed;
