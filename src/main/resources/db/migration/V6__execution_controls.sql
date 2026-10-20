ALTER TABLE agent_tool_call ADD COLUMN attempts INT NOT NULL DEFAULT 0;
CREATE TABLE agent_model_usage (
  call_id VARCHAR(36) PRIMARY KEY,
  run_id VARCHAR(36) NOT NULL,
  session_id VARCHAR(36) NOT NULL,
  execution_epoch BIGINT NOT NULL,
  kind VARCHAR(16) NOT NULL,
  estimated_input_tokens INT NOT NULL,
  reserved_tokens INT NOT NULL,
  actual_input_tokens BIGINT NULL,
  actual_output_tokens BIGINT NULL,
  created_at BIGINT NOT NULL,
  FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
CREATE INDEX model_usage_run ON agent_model_usage(run_id);
