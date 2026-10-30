-- Human input is a durable graph node, never a parked worker or model request.
ALTER TABLE agent_api_workflow ADD COLUMN execution_deadline BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow ADD COLUMN waiting_since BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow_node ADD COLUMN interaction_id VARCHAR(36);
ALTER TABLE agent_api_workflow_node ADD COLUMN interaction_expires_at BIGINT;

CREATE TABLE agent_execution_interaction (
 interaction_id VARCHAR(36) PRIMARY KEY,
 workflow_id VARCHAR(36) NOT NULL,
 node_id VARCHAR(32) NOT NULL,
 state VARCHAR(16) NOT NULL,
 revision BIGINT NOT NULL DEFAULT 1,
 title VARCHAR(256) NOT NULL,
 request_json LONGTEXT NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 response_schema_json LONGTEXT NOT NULL,
 response_json LONGTEXT,
 expires_at BIGINT NOT NULL,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 answered_at BIGINT NOT NULL DEFAULT 0,
 answer_key_id VARCHAR(36),
 UNIQUE(workflow_id,node_id),
 FOREIGN KEY(workflow_id,node_id) REFERENCES agent_api_workflow_node(workflow_id,node_id),
 FOREIGN KEY(answer_key_id) REFERENCES agent_api_key(key_id)
);
CREATE INDEX execution_interaction_expiry ON agent_execution_interaction(state,expires_at,workflow_id);

CREATE TABLE agent_execution_interaction_command (
 interaction_id VARCHAR(36) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 command_id VARCHAR(36) NOT NULL,
 receipt_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(interaction_id,idempotency_hash),
 FOREIGN KEY(interaction_id) REFERENCES agent_execution_interaction(interaction_id)
);
