-- Business admission receipts only; execution and quotas remain in generic services.
CREATE TABLE agent_review_pressure (
 scope_key VARCHAR(64) NOT NULL PRIMARY KEY,
 dispatch_paused BOOLEAN NOT NULL DEFAULT FALSE, intake_paused BOOLEAN NOT NULL DEFAULT FALSE,
 cooldown_until BIGINT NOT NULL DEFAULT 0, failures INT NOT NULL DEFAULT 0,
 cursor_at BIGINT NOT NULL DEFAULT 0, cursor_id VARCHAR(36) NOT NULL DEFAULT '',
 updated_at BIGINT NOT NULL
);
