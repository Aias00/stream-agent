-- Additive; legacy configuration, leases, UNKNOWNs and disabled states remain unchanged.
ALTER TABLE agent_application_schedule ADD COLUMN job_type VARCHAR(64) NOT NULL DEFAULT 'legacy.external';
ALTER TABLE agent_application_schedule ADD COLUMN job_schema_version INT NOT NULL DEFAULT 1;
ALTER TABLE agent_application_schedule ADD COLUMN job_input_json TEXT;
ALTER TABLE agent_application_schedule ADD COLUMN job_authority_json TEXT;
ALTER TABLE agent_application_schedule ADD COLUMN durable_invocation BOOLEAN NOT NULL DEFAULT FALSE;
-- Existing native PR aliases retain their original adapter. No row is enabled or replayed.
UPDATE agent_application_schedule SET job_type='review.native' WHERE job_key LIKE 'reviews:%';
ALTER TABLE agent_application_schedule_run ADD COLUMN schedule_revision BIGINT;
ALTER TABLE agent_application_schedule_run ADD COLUMN scheduled_at BIGINT;
ALTER TABLE agent_application_schedule_run ADD COLUMN job_authority_json TEXT;
CREATE UNIQUE INDEX uq_schedule_slot ON agent_application_schedule_run(client_id,schedule_id,schedule_revision,scheduled_at);
-- Authority/receipt ledger for the SAME ApiTask/Run; not a work queue.
CREATE TABLE agent_schedule_task (
 task_id VARCHAR(36) PRIMARY KEY,
 schedule_run_id VARCHAR(36) NOT NULL UNIQUE,
 client_id VARCHAR(64) NOT NULL,
 schedule_id VARCHAR(64) NOT NULL,
 schedule_revision BIGINT NOT NULL,
 scheduled_at BIGINT NOT NULL,
 scope_key VARCHAR(64) NOT NULL,
 authority_json TEXT NOT NULL,
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id),
 FOREIGN KEY(client_id,schedule_id) REFERENCES agent_application_schedule(client_id,schedule_id),
 UNIQUE(client_id,schedule_id,schedule_revision,scheduled_at)
);
