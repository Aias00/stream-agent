-- Frozen, encrypted mail intents and account-owned send receipts.
CREATE TABLE IF NOT EXISTS agent_google_mail_delivery (
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 operation_id VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 confirmation_hash VARCHAR(64) NOT NULL, connection_hash VARCHAR(64) NOT NULL,
 payload_cipher TEXT NOT NULL, status VARCHAR(16) NOT NULL,
 message_id VARCHAR(128), thread_id VARCHAR(128),
 created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,user_id,operation_id)
);
