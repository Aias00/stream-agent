ALTER TABLE agent_api_task ADD event_floor BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_task ADD events_expires_at BIGINT NULL;
ALTER TABLE agent_api_task ADD events_pruned INT NOT NULL DEFAULT 0;

CREATE INDEX agent_api_event_retention ON agent_api_task(protocol_version,events_pruned,events_expires_at,task_id);

-- Keep existing journals intact. Maintenance first assigns a full retention
-- window to historical terminal tasks; no historical row is expired here.
