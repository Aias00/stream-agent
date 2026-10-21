ALTER TABLE agent_session ADD COLUMN agent_id VARCHAR(64) NOT NULL DEFAULT 'default';
CREATE INDEX session_agent ON agent_session(agent_id);

CREATE TABLE agent_runtime_config (
  config_id VARCHAR(64) PRIMARY KEY,
  revision BIGINT NOT NULL,
  config_json TEXT NOT NULL,
  updated_at BIGINT NOT NULL
);

CREATE TABLE agent_user_policy (
  tenant_id VARCHAR(128) NOT NULL,
  user_id VARCHAR(128) NOT NULL,
  revision BIGINT NOT NULL,
  permissions_json TEXT NOT NULL,
  allowed_agents_json TEXT NULL,
  updated_at BIGINT NOT NULL,
  PRIMARY KEY (tenant_id,user_id)
);

ALTER TABLE agent_admin_audit ADD COLUMN actor_id VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE agent_admin_audit ADD COLUMN details_json TEXT NULL;
CREATE INDEX admin_audit_time ON agent_admin_audit(created_at,audit_id);

CREATE TABLE agent_admin_session (
  session_hash VARCHAR(64) PRIMARY KEY,
  csrf_hash VARCHAR(64) NOT NULL,
  actor_id VARCHAR(128) NOT NULL,
  key_fingerprint VARCHAR(64) NOT NULL,
  expires_at BIGINT NOT NULL,
  created_at BIGINT NOT NULL
);
CREATE INDEX admin_session_expiry ON agent_admin_session(expires_at);
