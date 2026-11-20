-- Additive defaults preserve every existing fixed-delay row and its next_run_at.
ALTER TABLE agent_application_schedule ADD COLUMN schedule_type VARCHAR(32) NOT NULL DEFAULT 'FIXED_INTERVAL';
ALTER TABLE agent_application_schedule ADD COLUMN cron_expression VARCHAR(128);
ALTER TABLE agent_application_schedule ADD COLUMN timezone VARCHAR(64) NOT NULL DEFAULT 'UTC';
