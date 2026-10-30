ALTER TABLE agent_session ADD execution_kind VARCHAR(16) NOT NULL DEFAULT 'CHAT';

CREATE TABLE agent_api_client (
 client_id VARCHAR(64) PRIMARY KEY,
 name VARCHAR(100) NOT NULL,
 environment VARCHAR(16) NOT NULL,
 enabled BOOLEAN NOT NULL,
 revision BIGINT NOT NULL,
 grants_json LONGTEXT NOT NULL,
 scopes_json LONGTEXT NOT NULL,
 max_pending INT NOT NULL,
 max_running INT NOT NULL,
 requests_per_minute INT NOT NULL,
 daily_tokens BIGINT NOT NULL,
 max_task_seconds INT NOT NULL,
 rate_window BIGINT NOT NULL DEFAULT 0,
 rate_count INT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL
);
CREATE TABLE agent_api_key (
 key_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 secret_hash VARCHAR(64) NOT NULL,
 scopes_json LONGTEXT NOT NULL,
 expires_at BIGINT NOT NULL,
 revoked BOOLEAN NOT NULL DEFAULT FALSE,
 created_at BIGINT NOT NULL,
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE INDEX api_key_client ON agent_api_key(client_id,created_at);
CREATE TABLE agent_api_capability (
 capability_id VARCHAR(100) NOT NULL,
 version VARCHAR(32) NOT NULL,
 enabled BOOLEAN NOT NULL,
 agent_id VARCHAR(64) NOT NULL,
 definition_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(capability_id,version)
);
CREATE TABLE agent_api_task (
 task_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 key_id VARCHAR(36) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 capability_id VARCHAR(100) NOT NULL,
 capability_version VARCHAR(32) NOT NULL,
 session_id VARCHAR(36) NOT NULL,
 run_id VARCHAR(36),
 definition_json LONGTEXT NOT NULL,
 business_reference_json VARCHAR(2048) NOT NULL,
 result_status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 result_json LONGTEXT,
 error_code VARCHAR(64),
 deadline BIGINT NOT NULL,
 created_at BIGINT NOT NULL,
 UNIQUE(client_id,idempotency_hash),
 UNIQUE(session_id),
 UNIQUE(run_id),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id),
 FOREIGN KEY(key_id) REFERENCES agent_api_key(key_id),
 FOREIGN KEY(session_id) REFERENCES agent_session(session_id),
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id)
);

CREATE INDEX api_task_client ON agent_api_task(client_id,created_at,task_id);
CREATE INDEX api_task_deadline ON agent_api_task(deadline,task_id);
