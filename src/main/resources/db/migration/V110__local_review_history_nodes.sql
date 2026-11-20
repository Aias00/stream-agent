-- Imported source projections stay immutable; only accepted task results are reconciled here.
CREATE TABLE agent_review_history_node (
 event_id VARCHAR(36) NOT NULL, node_id VARCHAR(128) NOT NULL,
 task_id VARCHAR(128) NOT NULL, source_hash VARCHAR(64) NOT NULL,
 receipt_json LONGTEXT NOT NULL, checked_at BIGINT NOT NULL,
 PRIMARY KEY(event_id,node_id)
);
