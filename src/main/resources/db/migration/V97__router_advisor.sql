CREATE TABLE IF NOT EXISTS agent_router_gate(account_hash VARCHAR(64) PRIMARY KEY);
CREATE TABLE IF NOT EXISTS agent_router_call (
 call_id VARCHAR(36) PRIMARY KEY, account_hash VARCHAR(64) NOT NULL,
 route_id VARCHAR(64) NOT NULL, model_name VARCHAR(200) NOT NULL,
 started_at BIGINT NOT NULL, deadline BIGINT NOT NULL, finished_at BIGINT NOT NULL DEFAULT 0,
 state VARCHAR(24) NOT NULL, input_tokens BIGINT NULL, output_tokens BIGINT NULL
);
