CREATE TABLE agent_conversation_speech (
 policy_id VARCHAR(64) NOT NULL, version VARCHAR(32) NOT NULL,
 definition_json LONGTEXT NOT NULL, enabled BOOLEAN NOT NULL DEFAULT TRUE, created_at BIGINT NOT NULL,
 PRIMARY KEY(policy_id,version)
);
CREATE TABLE agent_conversation_capability (
 capability_id VARCHAR(100) NOT NULL, version VARCHAR(32) NOT NULL,
 definition_json LONGTEXT NOT NULL, enabled BOOLEAN NOT NULL DEFAULT TRUE, created_at BIGINT NOT NULL,
 PRIMARY KEY(capability_id,version)
);
CREATE TABLE agent_conversation_grant (
 client_id VARCHAR(64) NOT NULL, capability_id VARCHAR(100) NOT NULL, version VARCHAR(32) NOT NULL,
 PRIMARY KEY(client_id,capability_id,version),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id),
 FOREIGN KEY(capability_id,version) REFERENCES agent_conversation_capability(capability_id,version)
);
CREATE TABLE agent_conversation (
 conversation_id VARCHAR(36) PRIMARY KEY, client_id VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL, business_subject VARCHAR(128) NOT NULL,
 capability_id VARCHAR(100) NOT NULL, capability_version VARCHAR(32) NOT NULL,
 session_id VARCHAR(36) NOT NULL UNIQUE, definition_json LONGTEXT NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'OPEN', created_at BIGINT NOT NULL, expires_at BIGINT NOT NULL,
 UNIQUE(client_id,idempotency_hash), FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id),
 FOREIGN KEY(session_id) REFERENCES agent_session(session_id)
);
CREATE INDEX conversation_scope ON agent_conversation(client_id,business_tenant,business_subject,created_at);
CREATE TABLE agent_conversation_turn (
 turn_id VARCHAR(36) PRIMARY KEY, conversation_id VARCHAR(36) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 run_id VARCHAR(36) NOT NULL UNIQUE, created_at BIGINT NOT NULL, deadline BIGINT NOT NULL,
 UNIQUE(conversation_id,idempotency_hash),
 FOREIGN KEY(conversation_id) REFERENCES agent_conversation(conversation_id),
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id)
);
