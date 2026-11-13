CREATE TABLE IF NOT EXISTS agent_capability_gap_gate(account_hash VARCHAR(64) PRIMARY KEY);
CREATE TABLE IF NOT EXISTS agent_capability_gap (
 gap_id VARCHAR(36) PRIMARY KEY,
 account_hash VARCHAR(64) NOT NULL,
 session_id VARCHAR(64) NULL,
 source VARCHAR(24) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 requirement_text LONGTEXT NULL,
 status VARCHAR(24) NOT NULL,
 occurrences INT NOT NULL DEFAULT 1,
 revision BIGINT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 expires_at BIGINT NOT NULL
);
CREATE INDEX idx_capability_gap_request ON agent_capability_gap(account_hash, request_hash);
CREATE INDEX idx_capability_gap_status ON agent_capability_gap(status, created_at);
CREATE INDEX idx_capability_gap_expiry ON agent_capability_gap(expires_at);
