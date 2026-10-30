-- Application credentials retain their app-wide tenant. These scopes add bounded
-- business-tenant and subject quotas without turning caller labels into credentials.
CREATE TABLE agent_api_tenant_policy (
 client_id VARCHAR(64) PRIMARY KEY,
 revision BIGINT NOT NULL,
 definition_json LONGTEXT NOT NULL,
 updated_at BIGINT NOT NULL,
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE TABLE agent_api_business_tenant (
 client_id VARCHAR(64) NOT NULL,
 tenant_hash VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,
 rate_window BIGINT NOT NULL DEFAULT 0,
 rate_count BIGINT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,tenant_hash),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE TABLE agent_api_business_subject (
 client_id VARCHAR(64) NOT NULL,
 tenant_hash VARCHAR(64) NOT NULL,
 subject_hash VARCHAR(64) NOT NULL,
 business_subject VARCHAR(128) NOT NULL,
 rate_window BIGINT NOT NULL DEFAULT 0,
 rate_count BIGINT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,tenant_hash,subject_hash),
 FOREIGN KEY(client_id,tenant_hash) REFERENCES agent_api_business_tenant(client_id,tenant_hash)
);
CREATE TABLE agent_api_session_scope (
 session_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,
 business_subject VARCHAR(128) NOT NULL,
 tenant_hash VARCHAR(64) NOT NULL,
 subject_hash VARCHAR(64) NOT NULL,
 FOREIGN KEY(session_id) REFERENCES agent_session(session_id),
 FOREIGN KEY(client_id,tenant_hash,subject_hash) REFERENCES agent_api_business_subject(client_id,tenant_hash,subject_hash)
);
CREATE INDEX api_session_scope_tenant ON agent_api_session_scope(client_id,tenant_hash,subject_hash,session_id);
CREATE TABLE agent_api_business_usage (
 client_id VARCHAR(64) NOT NULL,
 tenant_hash VARCHAR(64) NOT NULL,
 subject_hash VARCHAR(64) NOT NULL,
 period_key VARCHAR(16) NOT NULL,
 reserved_tokens BIGINT NOT NULL,
 PRIMARY KEY(client_id,tenant_hash,subject_hash,period_key),
 FOREIGN KEY(client_id,tenant_hash) REFERENCES agent_api_business_tenant(client_id,tenant_hash)
);
ALTER TABLE agent_api_workflow ADD COLUMN business_tenant VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE agent_api_workflow ADD COLUMN business_subject VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE agent_application_delegation ADD COLUMN business_tenant VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE agent_application_delegation ADD COLUMN business_subject VARCHAR(128) NOT NULL DEFAULT '';
