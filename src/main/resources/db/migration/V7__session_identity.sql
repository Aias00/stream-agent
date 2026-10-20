ALTER TABLE agent_session ADD COLUMN tenant_id VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE agent_session ADD COLUMN user_id VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE agent_session ADD COLUMN identity_json LONGTEXT NULL;
ALTER TABLE agent_session ADD COLUMN identity_expires_at BIGINT NOT NULL DEFAULT 0;
CREATE INDEX session_owner ON agent_session(tenant_id,user_id);
