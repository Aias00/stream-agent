ALTER TABLE agent_api_context_resource ADD COLUMN purged_at BIGINT;
ALTER TABLE agent_api_context_resource ADD COLUMN next_cleanup_at BIGINT NOT NULL DEFAULT 0;

-- Previously deleted unbound bodies already released their quota. Preserve their original
-- deletion time and immutable metadata/idempotency receipts; no retained body is changed.
UPDATE agent_api_context_resource SET purged_at=deleted_at WHERE body IS NULL AND deleted_at>0;
UPDATE agent_api_context_resource SET next_cleanup_at=9223372036854775807 WHERE body IS NULL;
CREATE INDEX api_context_cleanup ON agent_api_context_resource(next_cleanup_at,resource_id);
