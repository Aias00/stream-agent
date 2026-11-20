CREATE TABLE agent_review_expiry (
 event_id VARCHAR(36) NOT NULL PRIMARY KEY, expired_at BIGINT NOT NULL,
 manifest_json LONGTEXT NOT NULL
);
