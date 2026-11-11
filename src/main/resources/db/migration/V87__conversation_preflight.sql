CREATE TABLE IF NOT EXISTS agent_chat_routing_policy (policy_key INT PRIMARY KEY, revision BIGINT NOT NULL, definition_json TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS agent_chat_routing_session (session_id VARCHAR(36) PRIMARY KEY, automatic BOOLEAN NOT NULL, resolved BOOLEAN NOT NULL, FOREIGN KEY(session_id) REFERENCES agent_session(session_id) ON DELETE CASCADE);
CREATE TABLE IF NOT EXISTS agent_chat_preflight (run_id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36) NOT NULL, decision_json TEXT NOT NULL, FOREIGN KEY(run_id) REFERENCES agent_run(run_id) ON DELETE CASCADE);
