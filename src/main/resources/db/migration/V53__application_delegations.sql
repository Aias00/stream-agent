-- App-issued references are never bearer credentials. Sensitive upstream values are not stored here.
CREATE TABLE agent_managed_connection (
 client_id VARCHAR(64) NOT NULL,
 connection_id VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 enabled BOOLEAN NOT NULL,
 definition_json LONGTEXT NOT NULL,
 catalog_hash VARCHAR(64),
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,connection_id),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE TABLE agent_application_delegation_policy (
 client_id VARCHAR(64) PRIMARY KEY,
 revision BIGINT NOT NULL,
 definition_json LONGTEXT NOT NULL,
 updated_at BIGINT NOT NULL,
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE TABLE agent_application_delegation (
 delegation_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 key_id VARCHAR(36) NOT NULL,
 idempotency_hash VARCHAR(64) NOT NULL,
 request_hash VARCHAR(64) NOT NULL,
 definition_json LONGTEXT NOT NULL,
 receipt_json LONGTEXT NOT NULL,
 policy_revision BIGINT NOT NULL,
 expires_at BIGINT NOT NULL,
 revoked BOOLEAN NOT NULL DEFAULT FALSE,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 UNIQUE(client_id,idempotency_hash),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id),
 FOREIGN KEY(key_id) REFERENCES agent_api_key(key_id)
);
CREATE INDEX application_delegation_active ON agent_application_delegation(client_id,revoked,expires_at);
ALTER TABLE agent_api_workflow ADD COLUMN delegation_id VARCHAR(36);
ALTER TABLE agent_api_workflow ADD COLUMN delegation_json LONGTEXT;
ALTER TABLE agent_execution_interaction ADD COLUMN answer_delegation_id VARCHAR(36);
