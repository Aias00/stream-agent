-- Dormant business storage only. No schedules, credentials, imports or consumers are installed.
CREATE TABLE agent_review_repository (
 scope_key VARCHAR(64) NOT NULL, repository VARCHAR(201) NOT NULL,
 client_id VARCHAR(64) NOT NULL, business_tenant VARCHAR(128) NOT NULL,
 business_subject VARCHAR(128) NOT NULL, capability_id VARCHAR(100) NOT NULL,
 capability_version VARCHAR(32) NOT NULL, policy_hash VARCHAR(64) NOT NULL,
 publication VARCHAR(24) NOT NULL, enabled BOOLEAN NOT NULL,
 PRIMARY KEY(scope_key,repository)
);
CREATE TABLE agent_review_consumer (
 repository VARCHAR(201) NOT NULL PRIMARY KEY, owner VARCHAR(16) NOT NULL,
 scope_key VARCHAR(64) NOT NULL, epoch BIGINT NOT NULL,
 attestation VARCHAR(64) NOT NULL, updated_at BIGINT NOT NULL
);
CREATE TABLE agent_review_event (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY, scope_key VARCHAR(64) NOT NULL,
 repository VARCHAR(201) NOT NULL, item_number BIGINT NOT NULL, kind VARCHAR(8) NOT NULL,
 head_sha VARCHAR(64) NOT NULL, base_sha VARCHAR(64) NOT NULL, policy_hash VARCHAR(64) NOT NULL,
 dedup_hash VARCHAR(64) NOT NULL, event_key VARCHAR(128) NOT NULL,
 source VARCHAR(16) NOT NULL, snapshot_json LONGTEXT NOT NULL, state VARCHAR(32) NOT NULL,
 work_id VARCHAR(128), input_id VARCHAR(128), task_id VARCHAR(128), attempt_id VARCHAR(128), attention_id VARCHAR(128),
 protocol_version INT NOT NULL, result_json LONGTEXT, diagnostic VARCHAR(100) NOT NULL,
 lease_hash VARCHAR(64), lease_until BIGINT NOT NULL, lease_epoch BIGINT NOT NULL,
 created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL,
 legacy_id BIGINT, import_id VARCHAR(64), baseline_hash VARCHAR(64),
 UNIQUE(scope_key,dedup_hash)
);
CREATE INDEX idx_review_pending ON agent_review_event(scope_key,repository,state,created_at);
CREATE TABLE agent_review_delivery (
 delivery_id VARCHAR(36) NOT NULL PRIMARY KEY, scope_key VARCHAR(64) NOT NULL,
 repository VARCHAR(201) NOT NULL, item_number BIGINT NOT NULL,
 event_id VARCHAR(36) NOT NULL, head_sha VARCHAR(64) NOT NULL, action VARCHAR(24) NOT NULL,
 body LONGTEXT NOT NULL, author_id BIGINT NOT NULL, state VARCHAR(24) NOT NULL,
 review_id BIGINT, url TEXT, operation_id VARCHAR(36),
 import_id VARCHAR(64), updated_at BIGINT NOT NULL,
 UNIQUE(event_id,action)
);
CREATE INDEX idx_review_uncertain ON agent_review_delivery(repository,item_number,state);
CREATE TABLE agent_review_import (
 import_id VARCHAR(64) NOT NULL PRIMARY KEY, scope_key VARCHAR(64) NOT NULL,
 source_id VARCHAR(128) NOT NULL, source_hash VARCHAR(64) NOT NULL,
 status VARCHAR(24) NOT NULL, manifest_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL
);
CREATE TABLE agent_review_archive (
 import_id VARCHAR(64) NOT NULL, table_name VARCHAR(128) NOT NULL,
 `row_number` BIGINT NOT NULL, row_hash VARCHAR(64) NOT NULL, row_json LONGTEXT NOT NULL,
 PRIMARY KEY(import_id,table_name,`row_number`)
);
CREATE TABLE agent_review_audit (
 audit_id VARCHAR(36) NOT NULL PRIMARY KEY, scope_key VARCHAR(64) NOT NULL,
 actor VARCHAR(128) NOT NULL, action VARCHAR(64) NOT NULL,
 entity_id VARCHAR(128) NOT NULL, detail_json LONGTEXT NOT NULL, created_at BIGINT NOT NULL
);
