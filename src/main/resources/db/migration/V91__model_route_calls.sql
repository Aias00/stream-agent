CREATE TABLE IF NOT EXISTS agent_model_route_call (
 call_id VARCHAR(36) PRIMARY KEY,
 run_id VARCHAR(36) NOT NULL,
 session_id VARCHAR(36) NOT NULL,
 execution_epoch BIGINT NOT NULL,
 agent_id VARCHAR(256) NOT NULL,
 route_id VARCHAR(256) NOT NULL,
 provider_label VARCHAR(256) NOT NULL,
 model_name VARCHAR(256) NOT NULL,
 protocol VARCHAR(256) NOT NULL,
 admitted_at BIGINT NOT NULL,
 first_text_at BIGINT NOT NULL DEFAULT 0,
 finished_at BIGINT NOT NULL DEFAULT 0,
 state VARCHAR(24) NOT NULL,
 FOREIGN KEY(call_id) REFERENCES agent_model_usage(call_id) ON DELETE CASCADE
);
