CREATE TABLE agent_tenant_policy (
  tenant_id VARCHAR(128) PRIMARY KEY,
  max_active_runs INT NOT NULL,
  daily_tokens BIGINT NOT NULL,
  monthly_tokens BIGINT NOT NULL,
  updated_at BIGINT NOT NULL
);
CREATE TABLE agent_identity_block (
  tenant_id VARCHAR(128) NOT NULL,
  user_id VARCHAR(128) NOT NULL,
  created_at BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,user_id)
);
CREATE TABLE agent_tenant_usage (
  tenant_id VARCHAR(128) NOT NULL,
  period_key VARCHAR(16) NOT NULL,
  reserved_tokens BIGINT NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id,period_key)
);
CREATE TABLE agent_admin_audit (
  audit_id VARCHAR(36) PRIMARY KEY,
  tenant_id VARCHAR(128) NOT NULL,
  user_id VARCHAR(128) NOT NULL,
  action_name VARCHAR(32) NOT NULL,
  created_at BIGINT NOT NULL
);
