CREATE TABLE agent_output_maintenance (
    scope_key VARCHAR(64) NOT NULL,
    work_kind VARCHAR(16) NOT NULL,
    shard_id INT NOT NULL,
    cursor_id VARCHAR(36) NOT NULL DEFAULT '',
    lease_token VARCHAR(36) NULL,
    lease_until BIGINT NOT NULL DEFAULT 0,
    next_at BIGINT NOT NULL DEFAULT 0,
    failures INT NOT NULL DEFAULT 0,
    PRIMARY KEY(scope_key,work_kind,shard_id)
);
CREATE INDEX output_maintenance_due ON agent_output_maintenance(scope_key,work_kind,next_at,shard_id);
