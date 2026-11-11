-- Additive integration tables for account-owned Gmail authorization and drafts.
CREATE TABLE IF NOT EXISTS agent_google_connection (
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 token_cipher TEXT NOT NULL, updated_at BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,user_id)
);
CREATE TABLE IF NOT EXISTS agent_google_flow (
 state_hash VARCHAR(64) PRIMARY KEY, session_id VARCHAR(36) NOT NULL,
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 verifier_cipher TEXT NOT NULL, redirect_uri VARCHAR(512) NOT NULL,
 expires_at BIGINT NOT NULL, consumed INT NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS agent_google_draft (
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 operation_id VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 status VARCHAR(16) NOT NULL, draft_id VARCHAR(128), created_at BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,user_id,operation_id)
);
