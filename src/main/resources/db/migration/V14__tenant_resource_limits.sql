ALTER TABLE agent_tenant_policy ADD COLUMN max_connections INT NOT NULL DEFAULT 256;
ALTER TABLE agent_tenant_policy ADD COLUMN max_running_runs INT NOT NULL DEFAULT 4;
ALTER TABLE agent_tenant_policy ADD COLUMN last_dispatch_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_session ADD COLUMN connection_lease_until BIGINT NOT NULL DEFAULT 0;
CREATE INDEX tenant_connections ON agent_session(tenant_id, connection_lease_until);
CREATE INDEX run_ready ON agent_run(status, created_at, run_id);
