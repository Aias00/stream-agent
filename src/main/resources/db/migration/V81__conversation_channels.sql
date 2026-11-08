ALTER TABLE agent_run ADD caller_identity_json TEXT NULL;
CREATE TABLE agent_conversation_channel (
 session_id VARCHAR(36) NOT NULL,
 channel_id VARCHAR(32) NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(session_id,channel_id),
 FOREIGN KEY(session_id) REFERENCES agent_session(session_id)
);
CREATE TABLE agent_conversation_device (
 session_id VARCHAR(36) NOT NULL,
 channel_id VARCHAR(32) NOT NULL,
 device_id VARCHAR(64) NOT NULL,
 enabled BOOLEAN NOT NULL DEFAULT TRUE,
 connection_epoch BIGINT NOT NULL DEFAULT 0,
 input_seq BIGINT NOT NULL DEFAULT 0,
 last_ack_seq BIGINT NOT NULL DEFAULT 0,
 delivered_seq BIGINT NOT NULL DEFAULT 0,
 lease_until BIGINT NOT NULL DEFAULT 0,
 updated_at BIGINT NOT NULL,
 PRIMARY KEY(session_id,channel_id,device_id),
 FOREIGN KEY(session_id,channel_id) REFERENCES agent_conversation_channel(session_id,channel_id)
);
CREATE TABLE agent_conversation_channel_input (
 command_id VARCHAR(64) PRIMARY KEY,
 session_id VARCHAR(36) NOT NULL,
 channel_id VARCHAR(32) NOT NULL,
 device_id VARCHAR(64) NOT NULL,
 client_seq BIGINT NOT NULL,
 created_at BIGINT NOT NULL,
 UNIQUE(session_id,channel_id,device_id,client_seq),
 FOREIGN KEY(command_id) REFERENCES agent_command(command_id)
);
CREATE TABLE agent_conversation_playback (
 session_id VARCHAR(36) NOT NULL,
 channel_id VARCHAR(32) NOT NULL,
 device_id VARCHAR(64) NOT NULL,
 run_id VARCHAR(36) NOT NULL,
 delivered_seq BIGINT NOT NULL DEFAULT 0,
 played_seq BIGINT NOT NULL DEFAULT 0,
 discarded BOOLEAN NOT NULL DEFAULT FALSE,
 PRIMARY KEY(session_id,channel_id,device_id,run_id),
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id)
);
CREATE TABLE agent_conversation_receipt (
 session_id VARCHAR(36) NOT NULL,
 channel_id VARCHAR(32) NOT NULL,
 device_id VARCHAR(64) NOT NULL,
 client_seq BIGINT NOT NULL,
 command_id VARCHAR(64) NOT NULL,
 PRIMARY KEY(session_id,channel_id,device_id,client_seq),
 UNIQUE(session_id,channel_id,device_id,command_id),
 FOREIGN KEY(command_id) REFERENCES agent_command(command_id)
);

CREATE INDEX conversation_channel_input_session ON agent_conversation_channel_input(session_id,created_at);
