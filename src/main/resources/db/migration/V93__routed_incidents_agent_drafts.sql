CREATE TABLE IF NOT EXISTS agent_incident_agent_draft (
 incident_id VARCHAR(36) NOT NULL,
 task_type VARCHAR(64) NOT NULL,
 manifest_json TEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(incident_id, task_type),
 FOREIGN KEY(incident_id) REFERENCES agent_routed_incident(incident_id)
);
