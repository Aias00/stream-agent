CREATE TABLE agent_api_workflow (
 workflow_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 key_id VARCHAR(36) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 plan_json LONGTEXT NOT NULL,
 business_reference_json VARCHAR(2048) NOT NULL,
 status VARCHAR(16) NOT NULL,
 revision BIGINT NOT NULL DEFAULT 1,
 result_node VARCHAR(32) NOT NULL,
 max_parallel INT NOT NULL,
 max_tokens BIGINT NOT NULL,
 allocated_tokens BIGINT NOT NULL,
 deadline BIGINT NOT NULL,
 trace_parent VARCHAR(55) NOT NULL DEFAULT '',
 result_json LONGTEXT,
 error_code VARCHAR(64),
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 finished_at BIGINT NOT NULL DEFAULT 0,
 next_scan_at BIGINT NOT NULL DEFAULT 0,
 UNIQUE(client_id,idempotency_hash),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id),
 FOREIGN KEY(key_id) REFERENCES agent_api_key(key_id),
 CHECK (max_parallel BETWEEN 1 AND 4),
 CHECK (allocated_tokens > 0 AND allocated_tokens <= max_tokens)
);
CREATE INDEX api_workflow_scan ON agent_api_workflow(status,next_scan_at,workflow_id);
CREATE INDEX api_workflow_client ON agent_api_workflow(client_id,status,created_at);

CREATE TABLE agent_api_workflow_node (
 workflow_id VARCHAR(36) NOT NULL,
 node_id VARCHAR(32) NOT NULL,
 ordinal INT NOT NULL,
 plan_json LONGTEXT NOT NULL,
 definition_json LONGTEXT NOT NULL,
 max_tokens BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'WAITING',
 task_id VARCHAR(36),
 PRIMARY KEY(workflow_id,node_id),
 UNIQUE(task_id),
 FOREIGN KEY(workflow_id) REFERENCES agent_api_workflow(workflow_id),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);

CREATE TABLE agent_api_workflow_command (
 workflow_id VARCHAR(36) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 command_id VARCHAR(36) NOT NULL,
 receipt_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(workflow_id,idempotency_hash),
 FOREIGN KEY(workflow_id) REFERENCES agent_api_workflow(workflow_id)
);
