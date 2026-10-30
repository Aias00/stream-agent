-- Published executions share durable parent coordination; legacy DAGs retain their mode.
ALTER TABLE agent_api_workflow ADD COLUMN execution_mode VARCHAR(16) NOT NULL DEFAULT 'WORKFLOW';
ALTER TABLE agent_api_workflow ADD COLUMN execution_definition_json LONGTEXT;
ALTER TABLE agent_api_workflow ADD COLUMN execution_input_json LONGTEXT;
ALTER TABLE agent_api_workflow ADD COLUMN runtime_state_json LONGTEXT;
ALTER TABLE agent_api_workflow_node ADD COLUMN node_kind VARCHAR(16) NOT NULL DEFAULT 'TASK';
ALTER TABLE agent_api_workflow_node ADD COLUMN round_no INT NOT NULL DEFAULT 0;
