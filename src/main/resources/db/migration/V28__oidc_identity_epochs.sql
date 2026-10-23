ALTER TABLE agent_tenant_policy ADD COLUMN login_epoch BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_tenant_policy ADD COLUMN auth_epoch BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_user_account ADD COLUMN auth_epoch BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_oidc_flow ADD COLUMN login_epoch BIGINT NOT NULL DEFAULT 0;
