CREATE TABLE agent_review_preparation_failure (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY, scope_key VARCHAR(64) NOT NULL,
 status VARCHAR(16) NOT NULL, attempts INT NOT NULL, due_at BIGINT NOT NULL,
 error_code VARCHAR(100) NOT NULL, reason VARCHAR(2000) NOT NULL,
 snapshot_hash VARCHAR(64) NOT NULL, last_lease VARCHAR(64) NOT NULL, updated_at BIGINT NOT NULL
);
CREATE INDEX idx_review_preparation_due ON agent_review_preparation_failure(scope_key,status,due_at);
