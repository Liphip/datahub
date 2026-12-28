-- API-04/API-05: keys for the management and data APIs. Such a key acts as a service account
-- (api_keys.user_id) that cannot log in; its scopes are the abilities of that account's membership.
ALTER TABLE api_keys ADD COLUMN kind varchar(20) DEFAULT 'INGEST' NOT NULL;
ALTER TABLE api_keys ADD CONSTRAINT api_keys_kind_check
    CHECK (kind IN ('INGEST', 'MANAGEMENT') AND (kind = 'INGEST' OR user_id IS NOT NULL));
ALTER TABLE users ADD COLUMN is_service_account boolean DEFAULT false NOT NULL;
