ALTER TABLE agent_api_task ADD event_seq BIGINT NOT NULL DEFAULT 0;
CREATE TABLE agent_api_task_event (
 task_id VARCHAR(36) NOT NULL,
 event_seq BIGINT NOT NULL,
 event_type VARCHAR(32) NOT NULL,
 data_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(task_id,event_seq),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);
CREATE TABLE agent_api_stream_lease (
 stream_id VARCHAR(36) PRIMARY KEY,
 gateway_id VARCHAR(36) NOT NULL,
 client_id VARCHAR(64) NOT NULL,
 lease_until BIGINT NOT NULL,
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE INDEX api_stream_client ON agent_api_stream_lease(client_id,lease_until);
CREATE INDEX api_stream_gateway ON agent_api_stream_lease(gateway_id,lease_until);
CREATE INDEX api_stream_expiry ON agent_api_stream_lease(lease_until);
