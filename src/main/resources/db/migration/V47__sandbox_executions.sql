-- Physical sandbox attempts survive Worker loss; UNKNOWN tools are never re-executed here.
CREATE TABLE agent_sandbox_execution (
    execution_id VARCHAR(36) NOT NULL PRIMARY KEY,
    call_id VARCHAR(36) NOT NULL,
    run_id VARCHAR(36) NOT NULL,
    session_id VARCHAR(36) NOT NULL,
    execution_epoch BIGINT NOT NULL,
    owner_id VARCHAR(128) NOT NULL,
    backend_id VARCHAR(128) NOT NULL,
    container_name VARCHAR(64) NOT NULL,
    container_id VARCHAR(64) NOT NULL DEFAULT '',
    status VARCHAR(24) NOT NULL,
    deadline_at BIGINT NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL,
    next_cleanup_at BIGINT NOT NULL DEFAULT 0,
    cleanup_token VARCHAR(36) NOT NULL DEFAULT '',
    cleanup_lease_until BIGINT NOT NULL DEFAULT 0,
    cleanup_error VARCHAR(64) NOT NULL DEFAULT '',
    cleanup_actor VARCHAR(128) NOT NULL DEFAULT '',
    cleanup_reason VARCHAR(512) NOT NULL DEFAULT ''
);
CREATE UNIQUE INDEX sandbox_execution_call ON agent_sandbox_execution(call_id);
CREATE UNIQUE INDEX sandbox_execution_container ON agent_sandbox_execution(container_name);
CREATE INDEX sandbox_execution_reconcile ON agent_sandbox_execution(backend_id,status,next_cleanup_at);
