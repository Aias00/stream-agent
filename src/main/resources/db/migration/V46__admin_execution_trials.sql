CREATE TABLE agent_admin_execution_trial (
 task_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 actor_id VARCHAR(128) NOT NULL,
 created_at BIGINT NOT NULL,
 FOREIGN KEY(task_id) REFERENCES agent_api_workflow(workflow_id),
 FOREIGN KEY(client_id) REFERENCES agent_api_client(client_id)
);
CREATE INDEX admin_execution_trial_client ON agent_admin_execution_trial(client_id,created_at,task_id);
