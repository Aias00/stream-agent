CREATE TABLE IF NOT EXISTS agent_application_onboarding (
 client_id VARCHAR(64) PRIMARY KEY REFERENCES agent_api_client(client_id) ON DELETE CASCADE,
 request_hash VARCHAR(64) NOT NULL,
 created_at BIGINT NOT NULL
);
