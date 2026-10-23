CREATE TABLE agent_tool_capacity_lock (lock_id INT NOT NULL PRIMARY KEY);
INSERT INTO agent_tool_capacity_lock(lock_id) VALUES(1);

CREATE TABLE agent_tool_permit (
    call_id VARCHAR(36) NOT NULL PRIMARY KEY,
    permit_token VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    execution_epoch BIGINT NOT NULL,
    tenant_key VARCHAR(64) NOT NULL,
    tool_key VARCHAR(64) NOT NULL,
    lease_until BIGINT NOT NULL
);
CREATE INDEX tool_permit_expiry ON agent_tool_permit(lease_until);
