-- Durable, application-owned consumption checkpoints. API key rotation and
-- gateway leases do not change consumer identity or release unacknowledged data.
CREATE TABLE agent_api_event_consumer (
 task_id VARCHAR(36) NOT NULL,
 consumer_id VARCHAR(64) NOT NULL,
 preview BOOLEAN NOT NULL,
 last_ack_seq BIGINT NOT NULL DEFAULT 0,
 delivered_seq BIGINT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL,
 updated_at BIGINT NOT NULL,
 PRIMARY KEY(task_id,consumer_id),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id),
 CHECK(last_ack_seq >= 0 AND delivered_seq >= last_ack_seq)
);
