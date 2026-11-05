CREATE TABLE agent_conversation_input (
 input_id VARCHAR(36) PRIMARY KEY, conversation_id VARCHAR(36) NOT NULL,
 client_id VARCHAR(64) NOT NULL, business_tenant VARCHAR(128) NOT NULL, business_subject VARCHAR(128) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL, connection_epoch BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL, audio_bytes BIGINT NOT NULL DEFAULT 0,
 final_idempotency_hash VARCHAR(64), transcript LONGTEXT, turn_id VARCHAR(36), run_id VARCHAR(36),
 started_at BIGINT NOT NULL, deadline BIGINT NOT NULL, finished_at BIGINT,
 error_code VARCHAR(64), UNIQUE(conversation_id,idempotency_hash),
 FOREIGN KEY(conversation_id) REFERENCES agent_conversation(conversation_id)
);
CREATE INDEX conversation_input_active ON agent_conversation_input(client_id,status,deadline);
CREATE TABLE agent_conversation_user_memory (
 scope_hash VARCHAR(64) NOT NULL, memory_key VARCHAR(80) NOT NULL,
 body LONGTEXT, version BIGINT NOT NULL, expires_at BIGINT NOT NULL,
 deleted BOOLEAN NOT NULL DEFAULT FALSE, updated_at BIGINT NOT NULL,
 PRIMARY KEY(scope_hash,memory_key)
);
CREATE TABLE agent_conversation_reminder (
 reminder_id VARCHAR(36) PRIMARY KEY, conversation_id VARCHAR(36) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 body LONGTEXT NOT NULL, recipient_ref VARCHAR(128) NOT NULL,
 status VARCHAR(16) NOT NULL, due_at BIGINT NOT NULL, expires_at BIGINT NOT NULL,
 created_at BIGINT NOT NULL, UNIQUE(conversation_id,idempotency_hash),
 FOREIGN KEY(conversation_id) REFERENCES agent_conversation(conversation_id)
);
CREATE INDEX conversation_reminder_due ON agent_conversation_reminder(status,due_at);
CREATE TABLE agent_conversation_delivery (
 delivery_id VARCHAR(36) PRIMARY KEY, reminder_id VARCHAR(36) NOT NULL UNIQUE,
 conversation_id VARCHAR(36) NOT NULL, delivery_seq BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL, created_at BIGINT NOT NULL, acknowledged_at BIGINT,
 UNIQUE(conversation_id,delivery_seq),
 FOREIGN KEY(reminder_id) REFERENCES agent_conversation_reminder(reminder_id)
);
CREATE TABLE agent_conversation_operation (
 operation_id VARCHAR(36) PRIMARY KEY, conversation_id VARCHAR(36) NOT NULL,
 client_id VARCHAR(64) NOT NULL, scope_hash VARCHAR(64) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 connection_id VARCHAR(64) NOT NULL, operation_name VARCHAR(64) NOT NULL,
 resource_ref VARCHAR(128) NOT NULL, parameters_json LONGTEXT NOT NULL,
 authority_hash VARCHAR(64) NOT NULL, writes BOOLEAN NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'PREPARED', receipt_json LONGTEXT,
 created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL,
 UNIQUE(client_id,idempotency_hash), FOREIGN KEY(conversation_id) REFERENCES agent_conversation(conversation_id)
);
CREATE TABLE agent_conversation_business_grant (
 client_id VARCHAR(64) NOT NULL, connection_id VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL, enabled BOOLEAN NOT NULL,
 authority_hash VARCHAR(64) NOT NULL, resources_json LONGTEXT NOT NULL,
 PRIMARY KEY(client_id,connection_id), FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE INDEX conversation_input_expiry ON agent_conversation_input(status,deadline);
CREATE UNIQUE INDEX conversation_input_final_key ON agent_conversation_input(conversation_id,final_idempotency_hash);
CREATE INDEX conversation_user_memory_expiry ON agent_conversation_user_memory(deleted,expires_at);
CREATE INDEX conversation_reminder_expiry ON agent_conversation_reminder(status,expires_at);
CREATE INDEX conversation_operation_parent ON agent_conversation_operation(conversation_id);
