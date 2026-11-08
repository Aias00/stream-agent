CREATE TABLE agent_acl_policy (
 scope_id CHAR(64) PRIMARY KEY,
 agent_id VARCHAR(64) NOT NULL,
 client_id VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,
 revision BIGINT NOT NULL,
 definition_json LONGTEXT NOT NULL,
 updated_at BIGINT NOT NULL
);
CREATE INDEX agent_acl_agent ON agent_acl_policy(agent_id);
CREATE TABLE agent_run_acl (
 run_id VARCHAR(36) PRIMARY KEY,
 definition_json LONGTEXT NOT NULL,
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id)
);
