-- Isolated best-effort observations, never execution/usage authority. 2048 application slots.
CREATE TABLE agent_pi_observation (
 slot_id INT NOT NULL PRIMARY KEY,
 run_slot INT NOT NULL,
 physical_id VARCHAR(36) NOT NULL UNIQUE,
 run_id VARCHAR(36) NOT NULL,
 session_id VARCHAR(36) NOT NULL,
 execution_epoch BIGINT NOT NULL,
 created_at BIGINT NOT NULL,
 observed_at BIGINT NOT NULL,
 snapshot_json LONGTEXT NOT NULL,
 CHECK (OCTET_LENGTH(snapshot_json)<=32768),
 CHECK (slot_id>=0 AND slot_id<2048),
 CHECK (run_slot>=0 AND run_slot<16),
 UNIQUE(run_id,run_slot),
 FOREIGN KEY (physical_id) REFERENCES agent_sandbox_execution(execution_id) ON DELETE CASCADE,
 FOREIGN KEY (run_id) REFERENCES agent_run(run_id) ON DELETE CASCADE
);
CREATE INDEX pi_observation_run ON agent_pi_observation(run_id,execution_epoch);
CREATE INDEX pi_observation_retention ON agent_pi_observation(created_at);
