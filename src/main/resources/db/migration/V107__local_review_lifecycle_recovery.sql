-- Business receipts over generic WorkItem/Task lifecycle; no automatic consumers are installed.
CREATE TABLE agent_review_lifecycle (
 scope_key VARCHAR(64) NOT NULL, repository VARCHAR(201) NOT NULL, item_number BIGINT NOT NULL,
 state VARCHAR(24) NOT NULL, checked_at BIGINT NOT NULL, diagnostic VARCHAR(100) NOT NULL,
 PRIMARY KEY(scope_key,repository,item_number)
);
CREATE TABLE agent_review_resource_archive (
 event_id VARCHAR(36) NOT NULL, resource_id VARCHAR(36) NOT NULL,
 revision BIGINT NOT NULL, sha256 VARCHAR(64) NOT NULL, body LONGTEXT NOT NULL,
 archived_at BIGINT NOT NULL, released_at BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(event_id,resource_id)
);
CREATE TABLE agent_review_execution (
 event_id VARCHAR(36) NOT NULL, attempt_no INT NOT NULL,
 input_id VARCHAR(128) NOT NULL, attempt_id VARCHAR(128) NOT NULL, task_id VARCHAR(128) NOT NULL,
 request_json LONGTEXT NOT NULL, created_at BIGINT NOT NULL,
 PRIMARY KEY(event_id,attempt_no)
);
CREATE TABLE agent_review_command (
 scope_key VARCHAR(64) NOT NULL, key_hash VARCHAR(64) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 event_id VARCHAR(36) NOT NULL, receipt_json LONGTEXT NOT NULL,
 PRIMARY KEY(scope_key,key_hash)
);
CREATE TABLE agent_review_recovery (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY, status VARCHAR(24) NOT NULL,
 error_code VARCHAR(100) NOT NULL, retry_at BIGINT NOT NULL,
 attempt_count INT NOT NULL, task_id VARCHAR(128) NOT NULL
);
