-- Legacy rows remain uncertain. Only new engine writers use the durable pre-create fence.
ALTER TABLE agent_sandbox_execution ADD engine_create_state VARCHAR(24) NOT NULL DEFAULT 'UNKNOWN';
