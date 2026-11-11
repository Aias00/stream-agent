-- Application ownership remains unchanged; native account ownership is explicit in its own relation.
-- Reapplying the same nullable definition preserves existing account-owned work.
ALTER TABLE agent_work_item MODIFY COLUMN client_id VARCHAR(64) NULL;
CREATE TABLE IF NOT EXISTS agent_account_work (
 work_id VARCHAR(36) PRIMARY KEY,
 tenant_id VARCHAR(128) NOT NULL, user_id VARCHAR(128) NOT NULL,
 session_id VARCHAR(36) NOT NULL UNIQUE,
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id),
 FOREIGN KEY(session_id) REFERENCES agent_session(session_id)
);
CREATE TABLE IF NOT EXISTS agent_account_work_run (
 run_id VARCHAR(36) PRIMARY KEY,
 work_id VARCHAR(36) NOT NULL,
 attempt_no INT NOT NULL, input_kind VARCHAR(16) NOT NULL,
 UNIQUE(work_id,attempt_no),
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id),
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id)
);

CREATE TABLE IF NOT EXISTS agent_account_work_gate(owner_hash VARCHAR(64) PRIMARY KEY);
