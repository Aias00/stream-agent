-- Routing publications select existing capabilities; they never grant authority.
CREATE TABLE agent_route_policy (
 client_id VARCHAR(64) NOT NULL,
 policy_id VARCHAR(64) NOT NULL,
 policy_version VARCHAR(32) NOT NULL,
 policy_hash VARCHAR(64) NOT NULL,
 policy_json LONGTEXT NOT NULL,
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,policy_id,policy_version),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE TABLE agent_route_binding (
 client_id VARCHAR(64) PRIMARY KEY,
 revision BIGINT NOT NULL,
 policy_id VARCHAR(64) NOT NULL,
 policy_version VARCHAR(32) NOT NULL,
 mode VARCHAR(16) NOT NULL,
 updated_at BIGINT NOT NULL,
 FOREIGN KEY(client_id,policy_id,policy_version) REFERENCES agent_route_policy(client_id,policy_id,policy_version)
);
CREATE TABLE agent_route_binding_history (
 client_id VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 policy_id VARCHAR(64) NOT NULL,
 policy_version VARCHAR(32) NOT NULL,
 mode VARCHAR(16) NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,revision),
 FOREIGN KEY(client_id,policy_id,policy_version) REFERENCES agent_route_policy(client_id,policy_id,policy_version)
);
CREATE TABLE agent_route_decision (
 decision_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 scope_hash VARCHAR(64) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 policy_id VARCHAR(64) NOT NULL,
 policy_version VARCHAR(32) NOT NULL,
 policy_hash VARCHAR(64) NOT NULL,
 binding_revision BIGINT NOT NULL,
 decision_json LONGTEXT NOT NULL,
 task_id VARCHAR(36) NULL,
 business_tenant VARCHAR(128) NOT NULL DEFAULT '',
 business_subject VARCHAR(128) NOT NULL DEFAULT '',
 duration_ms BIGINT NOT NULL,
 created_at BIGINT NOT NULL,
 UNIQUE(client_id,idempotency_hash),
 FOREIGN KEY(client_id,policy_id,policy_version) REFERENCES agent_route_policy(client_id,policy_id,policy_version),
 FOREIGN KEY(task_id) REFERENCES agent_api_workflow(workflow_id)
);
CREATE INDEX route_decision_scope_created ON agent_route_decision(client_id,scope_hash,created_at,decision_id);
