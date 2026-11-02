CREATE TABLE agent_work_item (
 work_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,
 business_subject VARCHAR(128) NOT NULL,
 tenant_hash VARCHAR(64) NOT NULL,
 subject_hash VARCHAR(64) NOT NULL,
 goal VARCHAR(2000) NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
 revision BIGINT NOT NULL DEFAULT 1,
 created_at BIGINT NOT NULL,
 deadline BIGINT NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 UNIQUE(client_id,idempotency_hash),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE INDEX work_item_scope ON agent_work_item(client_id,tenant_hash,subject_hash,created_at,work_id);
CREATE TABLE agent_work_input (
 input_id VARCHAR(36) PRIMARY KEY,
 origin_work_id VARCHAR(36) NOT NULL,
 work_id VARCHAR(36) NOT NULL,
 event_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 body VARCHAR(4000) NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 task_id VARCHAR(36),
 route_count INT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL,
 UNIQUE(origin_work_id,event_hash),
 UNIQUE(task_id),
 FOREIGN KEY(origin_work_id) REFERENCES agent_work_item(work_id),
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);
CREATE INDEX work_input_pending ON agent_work_input(work_id,state,created_at,input_id);
CREATE TABLE agent_work_attempt (
 attempt_id VARCHAR(36) PRIMARY KEY,
 attempt_no INT NOT NULL,
 work_id VARCHAR(36) NOT NULL,
 input_id VARCHAR(36) NOT NULL UNIQUE,
 task_id VARCHAR(36) NOT NULL UNIQUE,
 request_hash VARCHAR(64) NOT NULL,
 created_at BIGINT NOT NULL,
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id),
 FOREIGN KEY(input_id) REFERENCES agent_work_input(input_id),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);
CREATE UNIQUE INDEX work_attempt_parent ON agent_work_attempt(work_id,attempt_no);
CREATE TABLE agent_work_command (
 work_id VARCHAR(36) NOT NULL,
 command_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 receipt_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(work_id,command_hash),
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id)
);
CREATE TABLE agent_work_report (
 report_id VARCHAR(36) PRIMARY KEY,
 work_id VARCHAR(36) NOT NULL,
 attempt_id VARCHAR(36) NOT NULL,
 kind VARCHAR(24) NOT NULL,
 summary VARCHAR(2000) NOT NULL,
 created_at BIGINT NOT NULL,
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id),
 FOREIGN KEY(attempt_id) REFERENCES agent_work_attempt(attempt_id)
);
CREATE INDEX work_report_parent ON agent_work_report(work_id,created_at,report_id);
CREATE TABLE agent_work_attention (
 attention_id VARCHAR(36) PRIMARY KEY,
 work_id VARCHAR(36) NOT NULL,
 report_id VARCHAR(36) NOT NULL UNIQUE,
 question VARCHAR(2000) NOT NULL,
 state VARCHAR(16) NOT NULL DEFAULT 'OPEN',
 response_input_id VARCHAR(36),
 created_at BIGINT NOT NULL,
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id),
 FOREIGN KEY(report_id) REFERENCES agent_work_report(report_id),
 FOREIGN KEY(response_input_id) REFERENCES agent_work_input(input_id)
);
CREATE INDEX work_attention_parent ON agent_work_attention(work_id,state,created_at,attention_id);

CREATE TABLE agent_work_history (
 event_id VARCHAR(36) PRIMARY KEY,
 work_id VARCHAR(36) NOT NULL,
 input_id VARCHAR(36),
 action VARCHAR(16) NOT NULL,
 target_work_id VARCHAR(36),
 reason VARCHAR(1000) NOT NULL,
 created_at BIGINT NOT NULL,
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id),
 FOREIGN KEY(input_id) REFERENCES agent_work_input(input_id),
 FOREIGN KEY(target_work_id) REFERENCES agent_work_item(work_id)
);
CREATE INDEX work_history_parent ON agent_work_history(work_id,created_at,event_id);
