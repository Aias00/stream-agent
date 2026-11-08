CREATE TABLE agent_conversation_metadata (
 session_id VARCHAR(36) PRIMARY KEY,
 title VARCHAR(160) NOT NULL,
 updated_at BIGINT NOT NULL,
 FOREIGN KEY (session_id) REFERENCES agent_session(session_id)
);
