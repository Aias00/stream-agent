-- Additive replacement controls. Original event/delivery rows remain immutable.
CREATE TABLE agent_review_delivery_hold (
 delivery_id VARCHAR(36) NOT NULL PRIMARY KEY, scope_key VARCHAR(64) NOT NULL,
 intent_hash VARCHAR(64) NOT NULL, source_hash VARCHAR(64) NOT NULL,
 evidence_hash VARCHAR(64) NOT NULL, reason VARCHAR(128) NOT NULL, created_at BIGINT NOT NULL
);
CREATE TABLE agent_review_runtime_policy (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY, scope_key VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL, paused BOOLEAN NOT NULL, note TEXT NOT NULL,
 actor VARCHAR(128) NOT NULL, updated_at BIGINT NOT NULL
);
