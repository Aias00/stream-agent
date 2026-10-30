-- Application knowledge stays outside native user/organization authorization.
CREATE TABLE agent_api_knowledge_library (
 client_id VARCHAR(64) NOT NULL,
 library_id VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 library_name VARCHAR(200) NOT NULL,
 enabled BOOLEAN NOT NULL,
 scope_kind VARCHAR(16) NOT NULL,
 allowed_agents_json LONGTEXT NOT NULL,
 updated_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,library_id),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE TABLE agent_api_knowledge_document (
 document_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 library_id VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,
 business_subject VARCHAR(128) NOT NULL,
 tenant_hash VARCHAR(64) NOT NULL,
 subject_hash VARCHAR(64) NOT NULL,
 title VARCHAR(256) NOT NULL,
 source VARCHAR(512) NOT NULL,
 sha256 VARCHAR(64) NOT NULL,
 fingerprint VARCHAR(64) NOT NULL,
 body LONGTEXT,
 character_count INT NOT NULL,
 byte_count INT NOT NULL,
 index_version VARCHAR(128) NOT NULL,
 created_at BIGINT NOT NULL,
 deleted_at BIGINT NOT NULL DEFAULT 0,
 UNIQUE(client_id,library_id,tenant_hash,subject_hash,fingerprint,deleted_at),
 FOREIGN KEY(client_id,library_id) REFERENCES agent_api_knowledge_library(client_id,library_id)
);
CREATE INDEX api_knowledge_document_scope ON agent_api_knowledge_document(client_id,library_id,tenant_hash,subject_hash,deleted_at);
CREATE TABLE agent_api_knowledge_chunk (
 chunk_id VARCHAR(36) PRIMARY KEY,
 document_id VARCHAR(36) NOT NULL,
 ordinal INT NOT NULL,
 body LONGTEXT NOT NULL,
 sha256 VARCHAR(64) NOT NULL,
 term_frequencies LONGTEXT NOT NULL,
 token_count INT NOT NULL,
 UNIQUE(document_id,ordinal),
 FOREIGN KEY(document_id) REFERENCES agent_api_knowledge_document(document_id)
);
CREATE TABLE agent_api_retrieval_profile (
 client_id VARCHAR(64) NOT NULL,
 profile_id VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 definition_json LONGTEXT NOT NULL,
 enabled BOOLEAN NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,profile_id,revision),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE TABLE agent_api_task_knowledge (
 task_id VARCHAR(36) NOT NULL,
 session_id VARCHAR(36) NOT NULL,
 client_id VARCHAR(64) NOT NULL,
 profile_id VARCHAR(64) NOT NULL,
 profile_revision BIGINT NOT NULL,
 library_id VARCHAR(64) NOT NULL,
 PRIMARY KEY(task_id,library_id),
 UNIQUE(session_id,library_id),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id),
 FOREIGN KEY(session_id) REFERENCES agent_session(session_id),
 FOREIGN KEY(client_id,profile_id,profile_revision) REFERENCES agent_api_retrieval_profile(client_id,profile_id,revision),
 FOREIGN KEY(client_id,library_id) REFERENCES agent_api_knowledge_library(client_id,library_id)
);
CREATE INDEX api_task_knowledge_library ON agent_api_task_knowledge(client_id,library_id,session_id);
CREATE INDEX api_task_knowledge_profile ON agent_api_task_knowledge(client_id,profile_id,profile_revision,session_id);
