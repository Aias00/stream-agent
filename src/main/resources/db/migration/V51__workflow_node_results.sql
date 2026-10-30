-- Durable node facts distinguish a conditional fallback from a node skipped on termination.
ALTER TABLE agent_api_workflow_node ADD COLUMN result_json LONGTEXT NULL;
ALTER TABLE agent_api_workflow_node ADD COLUMN finished_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow_node ADD COLUMN skip_reason VARCHAR(32) NULL;
ALTER TABLE agent_api_workflow_node ADD COLUMN source_path VARCHAR(512) NULL;
