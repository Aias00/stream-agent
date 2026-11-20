-- Additive browser authority only. No account, role, repository, or permission is bootstrapped.
-- V115 belongs to observability; V116 belongs to the resident-pool candidate.
CREATE TABLE agent_platform_authority_gate (
 id INT NOT NULL PRIMARY KEY, revision BIGINT NOT NULL
);
INSERT INTO agent_platform_authority_gate VALUES (1,0);
CREATE TABLE agent_platform_administrator (
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 enabled BOOLEAN NOT NULL, revision BIGINT NOT NULL,
 authority_source VARCHAR(512) NOT NULL, updated_at BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,user_id)
);
CREATE TABLE agent_browser_repository_grant (
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 scope_key VARCHAR(64) NOT NULL, repository VARCHAR(201) NOT NULL,
 client_id VARCHAR(64) NOT NULL, business_tenant VARCHAR(128) NOT NULL,
 business_subject VARCHAR(128) NOT NULL,
 enabled BOOLEAN NOT NULL, revision BIGINT NOT NULL,
 authority_source VARCHAR(512) NOT NULL, updated_at BIGINT NOT NULL,
 PRIMARY KEY(tenant_id,user_id,scope_key,repository)
);
CREATE TABLE agent_browser_authority_operation (
 operation_id VARCHAR(64) NOT NULL PRIMARY KEY,
 request_hash VARCHAR(64) NOT NULL, result_revision BIGINT NOT NULL,
 actor VARCHAR(256) NOT NULL, authority_source VARCHAR(512) NOT NULL,
 created_at BIGINT NOT NULL, kind VARCHAR(32) NOT NULL,
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL, previous_enabled BOOLEAN NOT NULL
);
