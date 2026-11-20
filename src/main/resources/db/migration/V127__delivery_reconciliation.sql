-- Generic read-only external delivery reconciliation queue. Never authorizes re-POSTing writes.
CREATE TABLE agent_delivery_reconciliation (
 operation_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 tool_key VARCHAR(100) NOT NULL,
 state VARCHAR(32) NOT NULL,
 attempts INT NOT NULL DEFAULT 0,
 max_attempts INT NOT NULL DEFAULT 3,
 next_check_at BIGINT NOT NULL,
 last_code VARCHAR(64),
 hold_reason VARCHAR(64),
 lease_owner VARCHAR(128),
 lease_until BIGINT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 FOREIGN KEY (operation_id) REFERENCES agent_delivery_tool_call(operation_id)
);
CREATE INDEX idx_delivery_recon_due
 ON agent_delivery_reconciliation (state, next_check_at, operation_id);
