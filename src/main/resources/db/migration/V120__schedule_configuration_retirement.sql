-- Archive schedule configuration without changing execution history or foreign keys.
ALTER TABLE agent_application_schedule ADD COLUMN deleted_at BIGINT NOT NULL DEFAULT 0;
