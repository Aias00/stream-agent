-- Plan B: independent engine-neutral host, process-slot and immutable lease identity.
-- Never changes or adopts agent_pi_pool_* rows. Nullable active identities enforce uniqueness.
CREATE TABLE agent_engine_pool (
 pool_id VARCHAR(48) NOT NULL PRIMARY KEY,
 config_hash VARCHAR(64) NOT NULL,
 max_hosts INT NOT NULL,
 max_slots INT NOT NULL,
 CHECK(max_hosts BETWEEN 1 AND 4),
 CHECK(max_slots BETWEEN 1 AND 2)
);
CREATE TABLE agent_engine_pool_host (
 pool_id VARCHAR(48) NOT NULL,
 host_slot INT NOT NULL,
 host_id VARCHAR(36) NOT NULL,
 host_generation BIGINT NOT NULL DEFAULT 0,
 config_hash VARCHAR(64) NOT NULL,
 partition_hash VARCHAR(64) NOT NULL DEFAULT '',
 daemon_id VARCHAR(128) NOT NULL,
 container_id VARCHAR(64) NOT NULL DEFAULT '',
 controller_id VARCHAR(36) NOT NULL DEFAULT '',
 state VARCHAR(16) NOT NULL DEFAULT 'EMPTY',
 lease_until BIGINT NOT NULL DEFAULT 0,
 born_at BIGINT NOT NULL DEFAULT 0,
 idle_at BIGINT NOT NULL DEFAULT 0,
 task_count INT NOT NULL DEFAULT 0,
 PRIMARY KEY(pool_id,host_slot),
 UNIQUE(host_id),
 FOREIGN KEY(pool_id) REFERENCES agent_engine_pool(pool_id),
 CHECK(host_slot BETWEEN 0 AND 3),
 CHECK(host_generation>=0),
 CHECK(state IN ('EMPTY','PROVISIONING','READY','DRAINING','QUARANTINED','UNKNOWN','REMOVING'))
);
CREATE TABLE agent_engine_pool_slot (
 pool_id VARCHAR(48) NOT NULL,
 host_slot INT NOT NULL,
 slot_id INT NOT NULL,
 lease_generation BIGINT NOT NULL DEFAULT 0,
 active_lease_id VARCHAR(36) NULL,
 active_run_id VARCHAR(36) NULL,
 PRIMARY KEY(pool_id,host_slot,slot_id),
 UNIQUE(active_lease_id),
 UNIQUE(active_run_id),
 FOREIGN KEY(pool_id,host_slot) REFERENCES agent_engine_pool_host(pool_id,host_slot),
 CHECK(slot_id BETWEEN 0 AND 1),
 CHECK(lease_generation>=0),
 CHECK((active_lease_id IS NULL AND active_run_id IS NULL) OR
       (active_lease_id IS NOT NULL AND active_run_id IS NOT NULL))
);
-- Identity is insert-only: lifecycle/outcome/evidence belong in a separate mutable row.
CREATE TABLE agent_engine_pool_lease (
 lease_id VARCHAR(36) NOT NULL PRIMARY KEY,
 pool_id VARCHAR(48) NOT NULL,
 host_slot INT NOT NULL,
 host_id VARCHAR(36) NOT NULL,
 host_generation BIGINT NOT NULL,
 slot_id INT NOT NULL,
 lease_generation BIGINT NOT NULL,
 daemon_id VARCHAR(128) NOT NULL,
 partition_hash VARCHAR(64) NOT NULL,
 config_hash VARCHAR(64) NOT NULL,
 controller_id VARCHAR(36) NOT NULL,
 run_id VARCHAR(36) NOT NULL,
 session_id VARCHAR(36) NOT NULL,
 execution_epoch BIGINT NOT NULL,
 worker_owner VARCHAR(128) NOT NULL,
 admission_json LONGTEXT NOT NULL,
 created_at BIGINT NOT NULL,
 CHECK(OCTET_LENGTH(admission_json)<=4096),
 UNIQUE(run_id,execution_epoch),
 UNIQUE(pool_id,host_slot,slot_id,lease_generation),
 FOREIGN KEY(pool_id,host_slot,slot_id) REFERENCES agent_engine_pool_slot(pool_id,host_slot,slot_id),
 CHECK(host_generation>0 AND lease_generation>0 AND execution_epoch>0)
);
CREATE TABLE agent_engine_pool_lease_state (
 lease_id VARCHAR(36) NOT NULL PRIMARY KEY,
 state VARCHAR(16) NOT NULL,
 outcome VARCHAR(16) NOT NULL DEFAULT 'UNSETTLED',
 settlement_hash VARCHAR(64) NOT NULL DEFAULT '',
 physical_receipt LONGTEXT NULL,
 stderr_bytes INT NOT NULL DEFAULT 0,
 stderr_sha256 VARCHAR(64) NOT NULL DEFAULT '',
 cleaned_at BIGINT NOT NULL DEFAULT 0,
 FOREIGN KEY(lease_id) REFERENCES agent_engine_pool_lease(lease_id),
 CHECK(state IN ('PREPARED','RUNNING','CLEANED','UNKNOWN')),
 CHECK(outcome IN ('UNSETTLED','ACCEPTED','ABORTED','REJECTED')),
 CHECK(stderr_bytes BETWEEN 0 AND 65536),
 CHECK(physical_receipt IS NULL OR OCTET_LENGTH(physical_receipt)<=32768)
);
CREATE INDEX engine_pool_recovery ON agent_engine_pool_host(pool_id,state,lease_until);
