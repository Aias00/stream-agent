ALTER TABLE agent_conversation_reminder ADD COLUMN next_check_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_conversation_reminder ADD COLUMN last_error VARCHAR(64);
CREATE INDEX conversation_reminder_retry ON agent_conversation_reminder(status,next_check_at,due_at);
ALTER TABLE agent_conversation_input ADD COLUMN trace_parent VARCHAR(128) NOT NULL DEFAULT '';
ALTER TABLE agent_conversation_operation ADD COLUMN read_owner VARCHAR(36);
ALTER TABLE agent_conversation_operation ADD COLUMN read_lease_until BIGINT NOT NULL DEFAULT 0;
