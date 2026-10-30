ALTER TABLE agent_api_workflow ADD event_seq BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow ADD event_floor BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow ADD events_expires_at BIGINT NULL;
ALTER TABLE agent_api_workflow ADD events_pruned INT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow ADD event_projection_json LONGTEXT;

CREATE INDEX execution_event_retention ON agent_api_workflow(events_pruned,events_expires_at,workflow_id);

CREATE TABLE agent_execution_event (
 task_id VARCHAR(36) NOT NULL,
 event_seq BIGINT NOT NULL,
 event_type VARCHAR(32) NOT NULL,
 data_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(task_id,event_seq),
 FOREIGN KEY(task_id) REFERENCES agent_api_workflow(workflow_id)
);

CREATE TABLE agent_execution_event_consumer (
 task_id VARCHAR(36) NOT NULL,
 consumer_id VARCHAR(64) NOT NULL,
 preview BOOLEAN NOT NULL,
 last_ack_seq BIGINT NOT NULL DEFAULT 0,
 delivered_seq BIGINT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 PRIMARY KEY(task_id,consumer_id),
 FOREIGN KEY(task_id) REFERENCES agent_api_workflow(workflow_id),
 CHECK(last_ack_seq >= 0 AND delivered_seq >= last_ack_seq)
);

-- Existing parents keep no fabricated history. The next coordination transaction
-- records a task.snapshot baseline; reads of historical terminal tasks stay read-only.
