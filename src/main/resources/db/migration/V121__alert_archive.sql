-- Explicit operator archive, not a recovery receipt; episode tombstones prevent stale replay.
CREATE TABLE agent_alert_archive (
 id VARCHAR(36) PRIMARY KEY,
 fingerprint VARCHAR(16) NOT NULL,
 starts_at BIGINT NOT NULL,
 archived_at BIGINT NOT NULL,
 actor_id VARCHAR(128) NOT NULL,
 operation_id VARCHAR(128) NOT NULL,
 event_json TEXT NOT NULL,
 UNIQUE (fingerprint,starts_at)
);
