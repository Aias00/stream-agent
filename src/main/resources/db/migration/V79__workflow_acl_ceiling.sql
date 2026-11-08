CREATE TABLE agent_workflow_acl (
 workflow_id VARCHAR(36) NOT NULL,
 agent_id VARCHAR(64) NOT NULL,
 agent_hash CHAR(64) NOT NULL,
 definition_json LONGTEXT NOT NULL,
 PRIMARY KEY(workflow_id,agent_hash),
 FOREIGN KEY(workflow_id) REFERENCES agent_api_workflow(workflow_id)
);
CREATE TABLE agent_session_acl_ceiling (
 session_id VARCHAR(36) PRIMARY KEY,
 workflow_id VARCHAR(36) NOT NULL,
 FOREIGN KEY(session_id) REFERENCES agent_session(session_id),
 FOREIGN KEY(workflow_id) REFERENCES agent_api_workflow(workflow_id)
);
CREATE TABLE agent_acl_readset (
 run_id VARCHAR(36) NOT NULL,
 owner_id VARCHAR(64) NOT NULL,
 definition_json LONGTEXT NOT NULL,
 PRIMARY KEY(run_id,owner_id),
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id)
);
