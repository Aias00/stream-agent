CREATE TABLE IF NOT EXISTS agent_routed_incident (
 incident_id VARCHAR(36) PRIMARY KEY,client_id VARCHAR(64) NOT NULL,key_id VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,business_subject VARCHAR(128) NOT NULL,
 scope_hash VARCHAR(64) NOT NULL,event_hash VARCHAR(64) NOT NULL,request_hash VARCHAR(64) NOT NULL,
 source_task VARCHAR(36),request_json LONGTEXT NOT NULL,status VARCHAR(32) NOT NULL,reason VARCHAR(64),
 decision_id VARCHAR(36),task_id VARCHAR(36),attempt_no INT NOT NULL DEFAULT 0,
 next_attempt_at BIGINT NOT NULL DEFAULT 0,created_at BIGINT NOT NULL,updated_at BIGINT NOT NULL,
 UNIQUE(client_id,scope_hash,event_hash),FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
