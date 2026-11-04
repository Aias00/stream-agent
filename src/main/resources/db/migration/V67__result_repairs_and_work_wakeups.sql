CREATE TABLE agent_result_original (
 run_id VARCHAR(36) NOT NULL,
 execution_epoch BIGINT NOT NULL,
 candidate_text LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 PRIMARY KEY(run_id,execution_epoch),
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id)
);
CREATE TABLE agent_result_repair (
 run_id VARCHAR(36) NOT NULL,
 execution_epoch BIGINT NOT NULL,
 attempt_no INT NOT NULL,
 mode VARCHAR(16) NOT NULL,
 status VARCHAR(16) NOT NULL,
 candidate_text LONGTEXT,
 error_code VARCHAR(64),
 started_at BIGINT NOT NULL,
 finished_at BIGINT NOT NULL DEFAULT 0,
 PRIMARY KEY(run_id,execution_epoch,attempt_no),
 FOREIGN KEY(run_id,execution_epoch) REFERENCES agent_result_original(run_id,execution_epoch)
);
ALTER TABLE agent_work_input ADD COLUMN lineage_root VARCHAR(36);
ALTER TABLE agent_work_input ADD COLUMN parent_input_id VARCHAR(36);
ALTER TABLE agent_work_input ADD COLUMN lineage_depth INT NOT NULL DEFAULT 0;
UPDATE agent_work_input SET lineage_root=input_id,lineage_depth=route_count;
CREATE TABLE agent_work_wakeup (
 wakeup_id VARCHAR(36) PRIMARY KEY,
 work_id VARCHAR(36) NOT NULL,
 wakeup_key VARCHAR(64) NOT NULL,
 wakeup_hash VARCHAR(64) NOT NULL,
 version INT NOT NULL,
 source_input_id VARCHAR(36) NOT NULL,
 about VARCHAR(1000) NOT NULL,
 due_at BIGINT NOT NULL,
 next_check_at BIGINT NOT NULL,
 status VARCHAR(16) NOT NULL DEFAULT 'SCHEDULED',
 input_id VARCHAR(36),
 last_error VARCHAR(64),
 created_at BIGINT NOT NULL,
 finished_at BIGINT NOT NULL DEFAULT 0,
 UNIQUE(work_id,wakeup_hash,version),
 FOREIGN KEY(work_id) REFERENCES agent_work_item(work_id),
 FOREIGN KEY(source_input_id) REFERENCES agent_work_input(input_id),
 FOREIGN KEY(input_id) REFERENCES agent_work_input(input_id)
);
CREATE INDEX work_wakeup_due ON agent_work_wakeup(status,next_check_at,wakeup_id);
CREATE INDEX work_wakeup_parent ON agent_work_wakeup(work_id,wakeup_hash,version);
