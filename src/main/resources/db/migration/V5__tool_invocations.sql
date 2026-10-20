CREATE TABLE agent_tool_call (
  call_id VARCHAR(36) PRIMARY KEY,
  run_id VARCHAR(36) NOT NULL,
  session_id VARCHAR(36) NOT NULL,
  execution_epoch BIGINT NOT NULL,
  ordinal INT NOT NULL,
  provider_call_id VARCHAR(128) NOT NULL,
  tool_name VARCHAR(64) NOT NULL,
  arguments_hash VARCHAR(64) NOT NULL,
  schema_hash VARCHAR(64) NOT NULL,
  is_write INT NOT NULL DEFAULT 0,
  status VARCHAR(32) NOT NULL,
  result_json LONGTEXT NOT NULL,
  error_code VARCHAR(64) NOT NULL DEFAULT '',
  created_at BIGINT NOT NULL,
  finished_at BIGINT NOT NULL DEFAULT 0,
  UNIQUE (run_id, ordinal),
  FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
CREATE INDEX tool_summary ON agent_tool_call(status, created_at);
