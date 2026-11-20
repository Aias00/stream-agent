-- Trusted adapter identity only. Does not create, enable, replay or reset any Run or business.
CREATE TABLE agent_run_admission (
 run_id VARCHAR(36) NOT NULL PRIMARY KEY,
 provider_id VARCHAR(64) NOT NULL,
 subject_id VARCHAR(128) NOT NULL,
 scope_key VARCHAR(64) NOT NULL,
 authority_epoch BIGINT NOT NULL
);
