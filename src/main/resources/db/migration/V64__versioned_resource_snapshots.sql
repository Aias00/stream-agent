CREATE TABLE agent_resource_snapshot (
    resource_id VARCHAR(36) PRIMARY KEY,
    client_id VARCHAR(64) NOT NULL,
    source_id VARCHAR(64) NOT NULL,
    source_kind VARCHAR(32) NOT NULL,
    source_fingerprint VARCHAR(64) NOT NULL,
    source_version VARCHAR(128) NOT NULL,
    idempotency_hash VARCHAR(64) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    CONSTRAINT fk_resource_snapshot_context FOREIGN KEY(resource_id) REFERENCES agent_api_context_resource(resource_id),
    CONSTRAINT uq_resource_snapshot_command UNIQUE(client_id,idempotency_hash)
);
