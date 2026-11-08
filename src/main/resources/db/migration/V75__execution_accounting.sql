ALTER TABLE agent_model_usage ADD COLUMN route_id VARCHAR(64);
ALTER TABLE agent_model_usage ADD COLUMN model_name VARCHAR(200);
ALTER TABLE agent_model_usage ADD COLUMN cached_input_tokens BIGINT;
ALTER TABLE agent_model_usage ADD COLUMN cache_write_input_tokens BIGINT;
ALTER TABLE agent_model_usage ADD COLUMN cache_usage_status VARCHAR(16) NOT NULL DEFAULT 'UNKNOWN';
ALTER TABLE agent_model_usage ADD COLUMN price_snapshot LONGTEXT;
CREATE TABLE agent_cost_policy (
  policy_version VARCHAR(64) PRIMARY KEY,
  fingerprint VARCHAR(64) NOT NULL,
  policy_json LONGTEXT NOT NULL,
  created_at BIGINT NOT NULL
);
CREATE TABLE agent_tool_usage (
  call_id VARCHAR(36) NOT NULL,
  execution_epoch BIGINT NOT NULL,
  attempt_no INT NOT NULL,
  run_id VARCHAR(36) NOT NULL,
  tool_name VARCHAR(64) NOT NULL,
  price_snapshot LONGTEXT,
  created_at BIGINT NOT NULL,
  PRIMARY KEY(call_id,execution_epoch,attempt_no),
  FOREIGN KEY(call_id) REFERENCES agent_tool_call(call_id),
  FOREIGN KEY(run_id) REFERENCES agent_run(run_id)
);
CREATE INDEX tool_usage_run ON agent_tool_usage(run_id);
CREATE TABLE agent_client_observation (
  task_id VARCHAR(36) NOT NULL,
  observation_id VARCHAR(36) NOT NULL,
  fingerprint VARCHAR(64) NOT NULL,
  body_json LONGTEXT NOT NULL,
  observed_at BIGINT NOT NULL,
  PRIMARY KEY(task_id,observation_id),
  FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);
CREATE INDEX client_observation_retention ON agent_client_observation(observed_at);
