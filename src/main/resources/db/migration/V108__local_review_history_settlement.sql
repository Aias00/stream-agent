-- Imported rows remain immutable; explicit accepted-task settlement has a separate receipt.
CREATE TABLE agent_review_history_settlement (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY, scope_key VARCHAR(64) NOT NULL,
 task_id VARCHAR(128) NOT NULL, result_json LONGTEXT NOT NULL,
 report_json LONGTEXT NOT NULL, settled_at BIGINT NOT NULL
);
