CREATE TABLE agent_execution_catalog (
 kind VARCHAR(16) NOT NULL,
 config_id VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 config_json LONGTEXT NOT NULL,
 updated_at BIGINT NOT NULL,
 PRIMARY KEY(kind,config_id)
);
