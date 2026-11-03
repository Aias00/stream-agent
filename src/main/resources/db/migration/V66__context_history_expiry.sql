ALTER TABLE agent_api_task ADD COLUMN context_history_expired_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow ADD COLUMN context_history_expired_at BIGINT NOT NULL DEFAULT 0;
CREATE INDEX api_context_history_expiry ON agent_api_context_resource(client_id,online_retained,purged_at,resource_id);
