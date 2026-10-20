CREATE TABLE agent_document (
  document_id VARCHAR(36) PRIMARY KEY,
  session_id VARCHAR(36) NOT NULL,
  fingerprint VARCHAR(64) NOT NULL,
  title VARCHAR(256) NOT NULL,
  source VARCHAR(512) NOT NULL,
  created_at BIGINT NOT NULL,
  UNIQUE (session_id, fingerprint),
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
CREATE TABLE agent_chunk (
  chunk_id VARCHAR(36) PRIMARY KEY,
  document_id VARCHAR(36) NOT NULL,
  session_id VARCHAR(36) NOT NULL,
  ordinal INT NOT NULL,
  body LONGTEXT NOT NULL,
  term_frequencies LONGTEXT NOT NULL,
  token_count INT NOT NULL,
  FOREIGN KEY (document_id) REFERENCES agent_document(document_id),
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
CREATE INDEX chunk_scope ON agent_chunk(session_id, document_id, ordinal);
CREATE TABLE agent_memory (
  memory_id VARCHAR(36) PRIMARY KEY,
  session_id VARCHAR(36) NOT NULL,
  memory_key VARCHAR(80) NOT NULL,
  body LONGTEXT NOT NULL,
  importance DOUBLE NOT NULL,
  expires_at BIGINT NOT NULL DEFAULT 0,
  version BIGINT NOT NULL DEFAULT 1,
  created_at BIGINT NOT NULL,
  updated_at BIGINT NOT NULL,
  UNIQUE (session_id, memory_key),
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
CREATE INDEX memory_expiry ON agent_memory(expires_at);
CREATE TABLE agent_run_context (
  run_id VARCHAR(36) PRIMARY KEY,
  session_id VARCHAR(36) NOT NULL,
  provenance LONGTEXT NOT NULL,
  context_characters INT NOT NULL,
  created_at BIGINT NOT NULL,
  FOREIGN KEY (run_id) REFERENCES agent_run(run_id),
  FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
