ALTER TABLE agent_application_schedule ADD COLUMN on_unknown VARCHAR(16) NOT NULL DEFAULT 'BLOCK';
ALTER TABLE agent_application_schedule_run ADD COLUMN completed_late_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_application_schedule_run ADD COLUMN receipt_next_run_at BIGINT;
CREATE TABLE agent_application_schedule_executor (
 client_id VARCHAR(64) NOT NULL PRIMARY KEY,
 last_seen_at BIGINT NOT NULL
);
CREATE INDEX idx_schedule_run_expiry ON agent_application_schedule_run(status,lease_until,run_id);
CREATE INDEX idx_schedule_run_unreconciled ON agent_application_schedule_run(client_id,status);
