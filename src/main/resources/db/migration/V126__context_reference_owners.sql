-- Append-only trusted owner receipts. No backfill, lifecycle replay, grants or body changes.
CREATE TABLE agent_context_reference (
 resource_id VARCHAR(36) NOT NULL,
 provider_id VARCHAR(64) NOT NULL,
 owner_kind VARCHAR(32) NOT NULL,
 owner_id VARCHAR(128) NOT NULL,
 owner_revision BIGINT NOT NULL,
 owner_fingerprint VARCHAR(64) NOT NULL,
 client_id VARCHAR(64) NOT NULL,
 tenant_hash VARCHAR(64) NOT NULL,
 subject_hash VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 sha256 VARCHAR(64) NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(resource_id,provider_id,owner_kind,owner_id),
 FOREIGN KEY(resource_id,revision,sha256) REFERENCES agent_api_context_resource(resource_id,revision,sha256)
);
CREATE TABLE agent_context_retirement (
 resource_id VARCHAR(36) PRIMARY KEY,
 revision BIGINT NOT NULL,
 sha256 VARCHAR(64) NOT NULL,
 policy_hash VARCHAR(64) NOT NULL,
 proof_hash VARCHAR(64) NOT NULL,
 retired_bytes BIGINT NOT NULL,
 retired_at BIGINT NOT NULL,
 FOREIGN KEY(resource_id,revision,sha256) REFERENCES agent_api_context_resource(resource_id,revision,sha256)
);
