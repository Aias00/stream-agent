CREATE TABLE agent_tool_capacity_policy (
    policy_id INT NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL,
    max_concurrent INT NOT NULL,
    max_tenant_concurrent INT NOT NULL,
    max_tool_concurrent INT NOT NULL,
    max_sandbox_concurrent INT NOT NULL,
    expiry_grace_ms BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
);

ALTER TABLE agent_tool_permit ADD COLUMN release_requested INT NOT NULL DEFAULT 0;
