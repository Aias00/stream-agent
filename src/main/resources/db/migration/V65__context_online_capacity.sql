-- Keep immutable audit/idempotency receipts without including them in hot admission scans.
ALTER TABLE agent_api_context_resource ADD COLUMN online_retained BOOLEAN NOT NULL DEFAULT TRUE;
UPDATE agent_api_context_resource SET online_retained=FALSE WHERE body IS NULL;
CREATE INDEX api_context_online_capacity ON agent_api_context_resource(client_id,online_retained,tenant_hash,subject_hash);
