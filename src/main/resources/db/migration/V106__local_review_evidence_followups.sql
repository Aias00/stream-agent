-- Dormant metadata over existing resources and WorkWakeups. No timers or imports are installed.
ALTER TABLE agent_review_repository ADD COLUMN resource_source VARCHAR(64) NOT NULL DEFAULT '';
CREATE TABLE agent_review_evidence (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY,
 refs_json LONGTEXT NOT NULL, comparison_json LONGTEXT NOT NULL, created_at BIGINT NOT NULL
);
CREATE TABLE agent_review_followup (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY, state VARCHAR(32) NOT NULL,
 wakeup_id VARCHAR(36), due_at BIGINT NOT NULL,
 snapshot_json LONGTEXT, fingerprint VARCHAR(64), evaluated_fingerprint VARCHAR(64),
 checked_at BIGINT NOT NULL
);
