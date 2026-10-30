CREATE TABLE agent_api_context_resource (
 resource_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,
 business_subject VARCHAR(128) NOT NULL,
 tenant_hash VARCHAR(64) NOT NULL,
 subject_hash VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 sha256 VARCHAR(64) NOT NULL,
 resource_name VARCHAR(200) NOT NULL,
 media_type VARCHAR(32) NOT NULL,
 body LONGTEXT,
 character_count INT NOT NULL,
 byte_count INT NOT NULL,
 created_key_id VARCHAR(36) NOT NULL,
 created_at BIGINT NOT NULL,
 deleted_at BIGINT NOT NULL DEFAULT 0,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 UNIQUE(client_id,idempotency_hash),
 UNIQUE(resource_id,revision,sha256),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE INDEX api_context_scope ON agent_api_context_resource(client_id,tenant_hash,subject_hash,resource_id);
CREATE TABLE agent_api_task_context (
 task_id VARCHAR(36) NOT NULL,
 ordinal INT NOT NULL,
 resource_id VARCHAR(36) NOT NULL,
 revision BIGINT NOT NULL,
 sha256 VARCHAR(64) NOT NULL,
 PRIMARY KEY(task_id,ordinal),
 UNIQUE(task_id,resource_id),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id),
 FOREIGN KEY(resource_id,revision,sha256) REFERENCES agent_api_context_resource(resource_id,revision,sha256)
);
CREATE INDEX api_context_task_resource ON agent_api_task_context(resource_id,task_id);
CREATE TABLE agent_api_workflow_context (
 workflow_id VARCHAR(36) NOT NULL,
 ordinal INT NOT NULL,
 resource_id VARCHAR(36) NOT NULL,
 revision BIGINT NOT NULL,
 sha256 VARCHAR(64) NOT NULL,
 PRIMARY KEY(workflow_id,ordinal),
 UNIQUE(workflow_id,resource_id),
 FOREIGN KEY(workflow_id) REFERENCES agent_api_workflow(workflow_id),
 FOREIGN KEY(resource_id,revision,sha256) REFERENCES agent_api_context_resource(resource_id,revision,sha256)
);
CREATE INDEX api_context_workflow_resource ON agent_api_workflow_context(resource_id,workflow_id);
