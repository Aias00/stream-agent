CREATE TABLE IF NOT EXISTS agent_incident_manual (
 incident_id VARCHAR(36) PRIMARY KEY,revision BIGINT NOT NULL,assignee VARCHAR(200),note VARCHAR(2000),evidence_ref VARCHAR(512),updated_at BIGINT NOT NULL,
 FOREIGN KEY(incident_id) REFERENCES agent_routed_incident(incident_id)
);
CREATE TABLE IF NOT EXISTS agent_incident_action (
 incident_id VARCHAR(36) NOT NULL,revision BIGINT NOT NULL,actor VARCHAR(200) NOT NULL,action VARCHAR(32) NOT NULL,
 note VARCHAR(2000) NOT NULL,evidence_ref VARCHAR(512) NOT NULL,created_at BIGINT NOT NULL,
 PRIMARY KEY(incident_id,revision),FOREIGN KEY(incident_id) REFERENCES agent_routed_incident(incident_id)
);
CREATE TABLE IF NOT EXISTS agent_incident_handler_attempt (
 incident_id VARCHAR(36) NOT NULL,attempt_no INT NOT NULL,decision_id VARCHAR(36),task_id VARCHAR(36),created_at BIGINT NOT NULL,
 PRIMARY KEY(incident_id,attempt_no),FOREIGN KEY(incident_id) REFERENCES agent_routed_incident(incident_id)
);
-- Retain existing receipts without reading the INSERT target in a subquery (unsupported by MySQL).
INSERT INTO agent_incident_handler_attempt(incident_id,attempt_no,decision_id,task_id,created_at)
 SELECT i.incident_id,i.attempt_no,i.decision_id,i.task_id,i.updated_at FROM agent_routed_incident i
 LEFT JOIN agent_incident_handler_attempt a ON a.incident_id=i.incident_id AND a.attempt_no=i.attempt_no
 WHERE i.decision_id IS NOT NULL AND a.incident_id IS NULL;
