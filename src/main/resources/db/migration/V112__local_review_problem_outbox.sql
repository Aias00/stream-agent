CREATE TABLE agent_review_problem (
 scope_key VARCHAR(64) NOT NULL, event_key VARCHAR(128) NOT NULL,
 event_id VARCHAR(36) NOT NULL, repository VARCHAR(201) NOT NULL, item_number BIGINT NOT NULL,
 head_sha VARCHAR(64) NOT NULL, report_json LONGTEXT NOT NULL, state VARCHAR(24) NOT NULL,
 incident_id VARCHAR(36), attempts INT NOT NULL DEFAULT 0, retry_at BIGINT NOT NULL DEFAULT 0,
 error_code VARCHAR(100), updated_at BIGINT NOT NULL,
 PRIMARY KEY(scope_key,event_key)
);
