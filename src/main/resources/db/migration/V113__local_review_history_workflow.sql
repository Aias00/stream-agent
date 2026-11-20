-- Derived observations only. Immutable imported rows and platform execution stay authoritative.
CREATE TABLE agent_review_history_workflow (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY, workflow_id VARCHAR(128) NOT NULL,
 source_hash VARCHAR(64) NOT NULL, receipt_json LONGTEXT NOT NULL, checked_at BIGINT NOT NULL
);
