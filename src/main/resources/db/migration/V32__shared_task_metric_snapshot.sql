CREATE TABLE agent_task_metrics_snapshot (
    slot_id INT PRIMARY KEY,
    lease_token VARCHAR(36),
    lease_until BIGINT NOT NULL DEFAULT 0,
    next_at BIGINT NOT NULL DEFAULT 0,
    collected_at BIGINT NOT NULL DEFAULT 0,
    snapshot_json LONGTEXT NOT NULL
);
INSERT INTO agent_task_metrics_snapshot(slot_id,snapshot_json) VALUES(1,'{}');
