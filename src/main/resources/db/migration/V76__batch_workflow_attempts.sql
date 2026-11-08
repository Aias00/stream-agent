ALTER TABLE agent_api_workflow ADD COLUMN batch_mode BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE agent_api_workflow_node ADD COLUMN attempt_no INT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow_node ADD COLUMN next_attempt_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_api_workflow_node ADD COLUMN error_code VARCHAR(64);
CREATE TABLE agent_api_workflow_node_attempt (
 workflow_id VARCHAR(36) NOT NULL,
 node_id VARCHAR(32) NOT NULL,
 attempt_no INT NOT NULL,
 task_id VARCHAR(36) NOT NULL,
 created_at BIGINT NOT NULL,
 finished_at BIGINT NOT NULL DEFAULT 0,
 status VARCHAR(32) NOT NULL,
 error_code VARCHAR(64),
 PRIMARY KEY(workflow_id,node_id,attempt_no),
 UNIQUE(task_id),
 FOREIGN KEY(workflow_id,node_id) REFERENCES agent_api_workflow_node(workflow_id,node_id),
 FOREIGN KEY(task_id) REFERENCES agent_api_task(task_id)
);
