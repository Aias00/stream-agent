CREATE TABLE agent_session (
  session_id VARCHAR(36) PRIMARY KEY,
  token_hash VARCHAR(64) NOT NULL,
  client_stream_id VARCHAR(64) NOT NULL,
  client_seq BIGINT NOT NULL DEFAULT 0,
  server_seq BIGINT NOT NULL DEFAULT 0,
  connection_epoch BIGINT NOT NULL DEFAULT 0,
  created_at BIGINT NOT NULL
);
CREATE TABLE agent_command (
  command_id VARCHAR(64) PRIMARY KEY,
  session_id VARCHAR(36) NOT NULL,
  client_seq BIGINT NOT NULL,
  fingerprint VARCHAR(64) NOT NULL,
  run_id VARCHAR(36),
  UNIQUE (session_id, client_seq),
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
CREATE TABLE agent_run (
  run_id VARCHAR(36) PRIMARY KEY,
  session_id VARCHAR(36) NOT NULL,
  command_id VARCHAR(64) NOT NULL,
  status VARCHAR(32) NOT NULL,
  input_text LONGTEXT NOT NULL,
  input_audio LONGBLOB,
  output_text LONGTEXT NOT NULL,
  execution_epoch BIGINT NOT NULL DEFAULT 0,
  owner_id VARCHAR(36),
  lease_until BIGINT NOT NULL DEFAULT 0,
  created_at BIGINT NOT NULL,
  updated_at BIGINT NOT NULL,
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
CREATE INDEX run_queue ON agent_run(status, lease_until);
CREATE INDEX run_session ON agent_run(session_id, created_at);
CREATE TABLE agent_step (
  run_id VARCHAR(36) NOT NULL,
  step_key VARCHAR(32) NOT NULL,
  status VARCHAR(32) NOT NULL,
  updated_at BIGINT NOT NULL,
  PRIMARY KEY (run_id, step_key),
  FOREIGN KEY (run_id) REFERENCES agent_run(run_id)
);
CREATE TABLE agent_event (
  event_id VARCHAR(36) PRIMARY KEY,
  session_id VARCHAR(36) NOT NULL,
  server_seq BIGINT NOT NULL,
  event_payload LONGBLOB NOT NULL,
  created_at BIGINT NOT NULL,
  UNIQUE (session_id, server_seq),
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
CREATE TABLE agent_outbox (
  event_id VARCHAR(36) PRIMARY KEY,
  session_id VARCHAR(36) NOT NULL,
  server_seq BIGINT NOT NULL,
  published INT NOT NULL DEFAULT 0,
  attempts INT NOT NULL DEFAULT 0,
  available_at BIGINT NOT NULL DEFAULT 0,
  FOREIGN KEY (event_id) REFERENCES agent_event(event_id)
);
CREATE INDEX outbox_pending ON agent_outbox(published, available_at);
