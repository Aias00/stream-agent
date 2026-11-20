-- Additive evidence on the existing Run ledger. No historical state, retry, grant or lease changes.
CREATE TABLE agent_run_recovery_decision (
 run_id VARCHAR(36) NOT NULL,
 execution_epoch BIGINT NOT NULL,
 stage VARCHAR(32) NOT NULL,
 original_code VARCHAR(128) NOT NULL,
 category VARCHAR(40) NOT NULL,
 reason VARCHAR(160) NOT NULL,
 cause_class VARCHAR(240) NOT NULL,
 code_location VARCHAR(380) NOT NULL,
 action VARCHAR(32) NOT NULL,
 retry_eligible BOOLEAN NOT NULL,
 next_retry_at BIGINT NOT NULL DEFAULT 0,
 terminal BOOLEAN NOT NULL,
 attention BOOLEAN NOT NULL,
 decided_at BIGINT NOT NULL,
 PRIMARY KEY(run_id,execution_epoch,stage),
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id)
);
