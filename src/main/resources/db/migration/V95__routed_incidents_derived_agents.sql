CREATE TABLE IF NOT EXISTS agent_incident_derived_agent (
 client_id VARCHAR(64) NOT NULL,
 task_type VARCHAR(64) NOT NULL,
 definition_id VARCHAR(64) NOT NULL,
 origin_incident_id VARCHAR(36) NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,task_type)
);
