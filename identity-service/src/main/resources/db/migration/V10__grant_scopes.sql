-- Prior codes could only authorize openid and the client's read scope.
ALTER TABLE identity.grant_code ADD COLUMN scopes text;
UPDATE identity.grant_code g SET scopes='openid ' || c.scope
  FROM identity.client c WHERE c.client_id=g.client;
ALTER TABLE identity.grant_code ALTER COLUMN scopes SET NOT NULL;
