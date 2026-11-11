-- Application ownership remains unchanged; native account ownership is explicit in its own relation.
-- Reapplying the same nullable definition preserves existing account-owned work.
ALTER TABLE agent_work_item MODIFY COLUMN client_id VARCHAR(64) NULL;
CREATE TABLE IF NOT EXISTS agent_account_work (
 work_id VARCHAR(36) PRIMARY KEY REFERENCES agent_work_item(work_id),
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 session_id VARCHAR(36) NOT NULL UNIQUE REFERENCES agent_session(session_id)
);
CREATE TABLE IF NOT EXISTS agent_account_work_run (
 run_id VARCHAR(36) PRIMARY KEY REFERENCES agent_run(run_id),
 work_id VARCHAR(36) NOT NULL REFERENCES agent_work_item(work_id),
 attempt_no INT NOT NULL, input_kind VARCHAR(16) NOT NULL,
 UNIQUE(work_id,attempt_no)
);

CREATE TABLE IF NOT EXISTS agent_account_work_gate(owner_hash VARCHAR(64) PRIMARY KEY);
