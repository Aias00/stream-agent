ALTER TABLE agent_run ADD retry_of_run VARCHAR(36);

CREATE TABLE agent_run_transition (
  transition_id BIGINT AUTO_INCREMENT PRIMARY KEY,
  run_id VARCHAR(36) NOT NULL,
  session_id VARCHAR(36) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  step_key VARCHAR(32),
  from_status VARCHAR(32),
  to_status VARCHAR(32) NOT NULL,
  reason_code VARCHAR(64) NOT NULL,
  owner_id VARCHAR(36),
  execution_epoch BIGINT NOT NULL,
  occurred_at BIGINT NOT NULL,
  FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);
CREATE INDEX transition_run ON agent_run_transition(run_id, transition_id);

CREATE TABLE agent_run_attempt (
  run_id VARCHAR(36) NOT NULL,
  execution_epoch BIGINT NOT NULL,
  owner_id VARCHAR(36) NOT NULL,
  status VARCHAR(32) NOT NULL,
  reason_code VARCHAR(64) NOT NULL,
  started_at BIGINT NOT NULL,
  finished_at BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (run_id, execution_epoch),
  FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);
