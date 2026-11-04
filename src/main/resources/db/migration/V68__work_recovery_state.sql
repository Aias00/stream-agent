CREATE TABLE agent_work_recovery (
 work_id VARCHAR(36) PRIMARY KEY,
 status VARCHAR(16) NOT NULL,
 error_code VARCHAR(64) NOT NULL,
 retry_at BIGINT NOT NULL DEFAULT 0,
 attempt_count INTEGER NOT NULL,
 updated_at BIGINT NOT NULL,
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id)
);
