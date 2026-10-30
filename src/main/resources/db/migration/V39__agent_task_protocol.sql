ALTER TABLE agent_api_task ADD protocol_version INT NOT NULL DEFAULT 1;
ALTER TABLE agent_api_task ADD revision BIGINT NOT NULL DEFAULT 0;

CREATE TABLE agent_api_command (
 task_id VARCHAR(36) NOT NULL,
 command_kind VARCHAR(16) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 command_id VARCHAR(36) NOT NULL,
 receipt_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(task_id,command_kind,idempotency_hash),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);
