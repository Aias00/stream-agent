CREATE TABLE agent_alert_event (
    id VARCHAR(36) NOT NULL PRIMARY KEY,
    fingerprint VARCHAR(16) NOT NULL,
    alertname VARCHAR(256) NOT NULL,
    status VARCHAR(16) NOT NULL,
    severity VARCHAR(32) NOT NULL,
    notify VARCHAR(16) NOT NULL,
    summary VARCHAR(1024) NOT NULL,
    summary_zh VARCHAR(1024) NOT NULL,
    description VARCHAR(4096) NOT NULL,
    labels_json VARCHAR(8192) NOT NULL,
    starts_at BIGINT NOT NULL,
    ends_at BIGINT,
    received_at BIGINT NOT NULL,
    group_key VARCHAR(1024) NOT NULL,
    CONSTRAINT uq_alert_episode UNIQUE (fingerprint, starts_at)
);
CREATE INDEX idx_alert_received ON agent_alert_event (received_at, id);
CREATE INDEX idx_alert_started ON agent_alert_event (starts_at);
CREATE INDEX idx_alert_filter ON agent_alert_event (notify, status, received_at, id);
CREATE INDEX idx_alert_status ON agent_alert_event (status, received_at, id);
