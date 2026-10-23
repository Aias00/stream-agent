ALTER TABLE agent_tenant_policy ADD COLUMN scim_mutation_window BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_tenant_policy ADD COLUMN scim_mutation_attempts INT NOT NULL DEFAULT 0;
