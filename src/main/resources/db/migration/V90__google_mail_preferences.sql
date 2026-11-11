-- Account-scoped Gmail sender preference; never stores OAuth credentials.
CREATE TABLE IF NOT EXISTS agent_google_mail_preference (
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 sender_email VARCHAR(254) NOT NULL, connection_hash VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL, updated_at BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,user_id)
);
