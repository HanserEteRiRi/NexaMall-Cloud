CREATE TABLE identity.client(
 client_id text PRIMARY KEY, domain text NOT NULL UNIQUE, redirect_uri text NOT NULL UNIQUE,
 audience text NOT NULL UNIQUE, scope text NOT NULL UNIQUE);
INSERT INTO identity.client VALUES
 ('buyer-pc','BUYER','http://127.0.0.1:9101/callback','buyer-api','buyer.read'),
 ('merchant-pc','MERCHANT','http://127.0.0.1:9102/callback','merchant-api','merchant.read'),
 ('platform-pc','PLATFORM','http://127.0.0.1:9103/callback','platform-api','platform.read');
GRANT SELECT ON identity.client TO identity_app;
