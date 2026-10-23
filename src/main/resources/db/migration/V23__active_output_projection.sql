CREATE TABLE agent_output_projection_registry (
    registry_id INT PRIMARY KEY
);
INSERT INTO agent_output_projection_registry(registry_id) VALUES(1);
CREATE TABLE agent_output_projection_scope (
    scope_key VARCHAR(64) PRIMARY KEY,
    created_at BIGINT NOT NULL
);
CREATE TABLE agent_output_active (
    scope_key VARCHAR(64) NOT NULL,
    session_id VARCHAR(36) NOT NULL,
    target_seq BIGINT NOT NULL,
    lease_token VARCHAR(36) NULL,
    lease_until BIGINT NOT NULL DEFAULT 0,
    next_at BIGINT NOT NULL,
    failures INT NOT NULL DEFAULT 0,
    PRIMARY KEY(scope_key,session_id),
    FOREIGN KEY(scope_key) REFERENCES agent_output_projection_scope(scope_key),
    FOREIGN KEY(session_id) REFERENCES agent_session(session_id)
);
CREATE INDEX output_active_due ON agent_output_active(scope_key,next_at,session_id);
