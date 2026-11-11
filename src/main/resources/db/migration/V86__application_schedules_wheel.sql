CREATE TABLE IF NOT EXISTS agent_application_schedule_due (
 client_id VARCHAR(64) NOT NULL,
 schedule_id VARCHAR(64) NOT NULL,
 schedule_revision BIGINT NOT NULL,
 due_at BIGINT NOT NULL,
 ready_at BIGINT NOT NULL,
 PRIMARY KEY(client_id,schedule_id),
 FOREIGN KEY(client_id,schedule_id) REFERENCES agent_application_schedule(client_id,schedule_id)
);
