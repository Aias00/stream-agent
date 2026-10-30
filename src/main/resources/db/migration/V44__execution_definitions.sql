CREATE TABLE agent_execution_definition (
 definition_id VARCHAR(100) NOT NULL,
 version VARCHAR(32) NOT NULL,
 mode VARCHAR(16) NOT NULL,
 definition_json LONGTEXT NOT NULL,
 definition_hash VARCHAR(64) NOT NULL,
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(definition_id,version)
);

CREATE TABLE agent_execution_grant_revision (
 client_id VARCHAR(64) PRIMARY KEY,
 revision BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);

CREATE TABLE agent_execution_grant (
 client_id VARCHAR(64) NOT NULL,
 definition_id VARCHAR(100) NOT NULL,
 definition_version VARCHAR(32) NOT NULL,
 PRIMARY KEY(client_id,definition_id,definition_version),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id),
 FOREIGN KEY(definition_id,definition_version) REFERENCES agent_execution_definition(definition_id,version)
);
