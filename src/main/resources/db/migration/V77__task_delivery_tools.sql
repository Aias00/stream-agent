CREATE TABLE agent_delivery_tool_policy (
 agent_id VARCHAR(100) PRIMARY KEY,
 revision BIGINT NOT NULL,
 definition_json LONGTEXT NOT NULL
);
CREATE TABLE agent_task_delivery_policy (
 task_id VARCHAR(36) PRIMARY KEY,
 catalog_hash VARCHAR(64) NOT NULL,
 definition_json LONGTEXT NOT NULL,
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);
CREATE TABLE agent_delivery_tool_call (
 operation_id VARCHAR(36) PRIMARY KEY,
 task_id VARCHAR(36) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 request_json LONGTEXT NOT NULL,
 status VARCHAR(32) NOT NULL,
 receipt_json LONGTEXT,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 UNIQUE(task_id,idempotency_hash),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);
