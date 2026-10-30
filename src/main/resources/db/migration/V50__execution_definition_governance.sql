CREATE TABLE agent_execution_definition_draft (
 draft_id VARCHAR(36) PRIMARY KEY,
 revision BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL,
 publication_json LONGTEXT NOT NULL,
 published_definition_hash VARCHAR(64),
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 CHECK(revision > 0),
 CHECK(status IN ('DRAFT','PUBLISHED','ARCHIVED'))
);
CREATE INDEX execution_draft_status ON agent_execution_definition_draft(status,draft_id);

CREATE TABLE agent_execution_binding (
 client_id VARCHAR(64) NOT NULL,
 binding_name VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 definition_id VARCHAR(100) NOT NULL,
 definition_version VARCHAR(32) NOT NULL,
 enabled BOOLEAN NOT NULL,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,binding_name),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id),
 FOREIGN KEY(definition_id,definition_version) REFERENCES agent_execution_definition(definition_id,version),
 CHECK(revision > 0)
);

CREATE TABLE agent_execution_binding_history (
 client_id VARCHAR(64) NOT NULL,
 binding_name VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 definition_id VARCHAR(100) NOT NULL,
 definition_version VARCHAR(32) NOT NULL,
 enabled BOOLEAN NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,binding_name,revision),
 FOREIGN KEY(client_id,binding_name) REFERENCES agent_execution_binding(client_id,binding_name),
 FOREIGN KEY(definition_id,definition_version) REFERENCES agent_execution_definition(definition_id,version),
 CHECK(revision > 0)
);
