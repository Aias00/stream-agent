CREATE TABLE IF NOT EXISTS agent_incident_autonomy (
 incident_id VARCHAR(36) PRIMARY KEY,root_task_type VARCHAR(64) NOT NULL,next_task_type VARCHAR(64) NOT NULL,
 instruction VARCHAR(10000) NOT NULL,hops INT NOT NULL,last_task_id VARCHAR(36),updated_at BIGINT NOT NULL,
 FOREIGN KEY(incident_id) REFERENCES agent_routed_incident(incident_id)
);
