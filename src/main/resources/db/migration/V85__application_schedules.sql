CREATE TABLE IF NOT EXISTS agent_application_schedule (
 client_id VARCHAR(64) NOT NULL,
 schedule_id VARCHAR(64) NOT NULL,
 revision BIGINT NOT NULL,
 job_key VARCHAR(128) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,
 business_subject VARCHAR(256) NOT NULL,
 enabled BOOLEAN NOT NULL,
 interval_seconds INT NOT NULL,
 next_run_at BIGINT NOT NULL,
 active_run VARCHAR(36),
 failures INT NOT NULL DEFAULT 0,
 PRIMARY KEY(client_id,schedule_id)
);
CREATE TABLE IF NOT EXISTS agent_application_schedule_run (
 run_id VARCHAR(36) PRIMARY KEY,
 client_id VARCHAR(64) NOT NULL,
 schedule_id VARCHAR(64) NOT NULL,
 business_tenant VARCHAR(128) NOT NULL,
 business_subject VARCHAR(256) NOT NULL,
 job_key VARCHAR(128) NOT NULL,
 lease_hash VARCHAR(64) NOT NULL,
 lease_until BIGINT NOT NULL,
 status VARCHAR(32) NOT NULL,
 code VARCHAR(64),
 created_at BIGINT NOT NULL,
 finished_at BIGINT NOT NULL DEFAULT 0,
 FOREIGN KEY(client_id,schedule_id) REFERENCES agent_application_schedule(client_id,schedule_id)
);

