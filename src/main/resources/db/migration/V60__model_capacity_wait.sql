ALTER TABLE agent_run ADD COLUMN model_not_before BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_run ADD COLUMN model_wait_deadline BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_run ADD COLUMN model_wait_attempts INT NOT NULL DEFAULT 0;

CREATE INDEX run_model_ready ON agent_run(status,model_not_before,created_at,run_id);
CREATE INDEX run_model_wait_expiry ON agent_run(status,model_wait_deadline,run_id);
