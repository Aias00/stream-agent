ALTER TABLE agent_login_session ADD COLUMN sid_hash VARCHAR(64) NULL;
CREATE INDEX login_oidc_subject ON agent_login_session(provider_key,subject_hash,revoked);
CREATE INDEX login_oidc_sid ON agent_login_session(provider_key,sid_hash,revoked);
CREATE TABLE agent_oidc_logout_lock (lock_id INT NOT NULL PRIMARY KEY);
INSERT INTO agent_oidc_logout_lock(lock_id) VALUES(1);
CREATE TABLE agent_oidc_logout_event (
    provider_key VARCHAR(64) NOT NULL,
    jti_hash VARCHAR(64) NOT NULL,
    subject_hash VARCHAR(64) NULL,
    sid_hash VARCHAR(64) NULL,
    issued_at BIGINT NOT NULL,
    expires_at BIGINT NOT NULL,
    PRIMARY KEY(provider_key,jti_hash)
);
CREATE INDEX oidc_logout_expiry ON agent_oidc_logout_event(expires_at);
