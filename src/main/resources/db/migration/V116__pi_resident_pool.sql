-- Independent resident-container and process lease authority. Never reuse sandbox container rows.
CREATE TABLE agent_pi_pool_slot (
 pool_id VARCHAR(48) NOT NULL,
 slot_id INT NOT NULL,
 config_hash VARCHAR(64) NOT NULL,
 container_generation VARCHAR(36) NOT NULL,
 lease_generation BIGINT NOT NULL,
 daemon_id VARCHAR(128) NOT NULL,
 partition_hash VARCHAR(64) NOT NULL,
 container_id VARCHAR(64) NOT NULL,
 root_path VARCHAR(200) NOT NULL,
 state VARCHAR(16) NOT NULL,
 owner_id VARCHAR(64) NOT NULL,
 physical_id VARCHAR(36) NOT NULL,
 lease_until BIGINT NOT NULL,
 born_at BIGINT NOT NULL,
 idle_at BIGINT NOT NULL,
 task_count INT NOT NULL,
 drain_flag INT NOT NULL DEFAULT 0,
 PRIMARY KEY(pool_id,slot_id),
 CHECK(slot_id>=0 AND slot_id<4)
);
CREATE TABLE agent_pi_pool_lease (
 physical_id VARCHAR(36) NOT NULL PRIMARY KEY,
 pool_id VARCHAR(48) NOT NULL,
 slot_id INT NOT NULL,
 container_generation VARCHAR(36) NOT NULL,
 lease_generation BIGINT NOT NULL,
 daemon_id VARCHAR(128) NOT NULL,
 partition_hash VARCHAR(64) NOT NULL,
 run_id VARCHAR(36) NOT NULL,
 session_id VARCHAR(36) NOT NULL,
 execution_epoch BIGINT NOT NULL,
 worker_owner VARCHAR(128) NOT NULL,
 owner_id VARCHAR(64) NOT NULL,
 state VARCHAR(16) NOT NULL,
 created_at BIGINT NOT NULL,
 cleaned_at BIGINT NOT NULL DEFAULT 0,
 UNIQUE(run_id,execution_epoch),
 UNIQUE(pool_id,slot_id,container_generation,lease_generation),
 FOREIGN KEY(pool_id,slot_id) REFERENCES agent_pi_pool_slot(pool_id,slot_id)
);
CREATE INDEX pi_pool_recovery ON agent_pi_pool_slot(pool_id,state,lease_until);
CREATE TABLE agent_pi_pool_observation (
 slot_id INT NOT NULL PRIMARY KEY,
 run_slot INT NOT NULL,
 physical_id VARCHAR(36) NOT NULL UNIQUE,
 run_id VARCHAR(36) NOT NULL,
 session_id VARCHAR(36) NOT NULL,
 execution_epoch BIGINT NOT NULL,
 created_at BIGINT NOT NULL,
 observed_at BIGINT NOT NULL,
 snapshot_json LONGTEXT NOT NULL,
 CHECK(OCTET_LENGTH(snapshot_json)<=32768),
 CHECK(slot_id>=0 AND slot_id<2048),
 CHECK(run_slot>=0 AND run_slot<16),
 UNIQUE(run_id,run_slot),
 FOREIGN KEY(physical_id) REFERENCES agent_pi_pool_lease(physical_id),
 FOREIGN KEY(run_id) REFERENCES agent_run(run_id) ON DELETE CASCADE
);
CREATE INDEX pi_pool_observation_run ON agent_pi_pool_observation(run_id,execution_epoch);
