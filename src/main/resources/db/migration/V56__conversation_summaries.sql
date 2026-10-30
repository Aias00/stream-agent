CREATE TABLE agent_conversation_summary (
    session_id VARCHAR(36) PRIMARY KEY,
    context_key VARCHAR(64) NOT NULL,
    revision BIGINT NOT NULL,
    covered_client_seq BIGINT NOT NULL,
    summary_text LONGTEXT NOT NULL,
    source_sha256 VARCHAR(64) NOT NULL,
    source_truncated BOOLEAN NOT NULL DEFAULT FALSE,
    updated_at BIGINT NOT NULL,
    FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
