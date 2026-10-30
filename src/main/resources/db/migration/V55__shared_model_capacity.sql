CREATE TABLE agent_model_capacity_lock (
    lock_id INT NOT NULL PRIMARY KEY
);
INSERT INTO agent_model_capacity_lock(lock_id) VALUES(1);

CREATE TABLE agent_model_capacity_policy (
    policy_id INT NOT NULL PRIMARY KEY,
    revision BIGINT NOT NULL,
    policy_json TEXT NOT NULL,
    updated_at BIGINT NOT NULL
);

CREATE TABLE agent_model_capacity_window (
    bucket_id VARCHAR(64) NOT NULL PRIMARY KEY,
    minute_start BIGINT NOT NULL,
    request_count BIGINT NOT NULL,
    reserved_tokens BIGINT NOT NULL
);

CREATE TABLE agent_model_permit (
    call_id VARCHAR(36) NOT NULL PRIMARY KEY,
    permit_token VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    execution_epoch BIGINT NOT NULL,
    bucket_id VARCHAR(64) NOT NULL,
    lease_until BIGINT NOT NULL
);
CREATE INDEX ix_model_permit_bucket_lease ON agent_model_permit(bucket_id,lease_until);
