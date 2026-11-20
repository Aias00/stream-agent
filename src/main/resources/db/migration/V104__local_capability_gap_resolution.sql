-- Additive only. Historical requests have no identity ceiling and cannot be resolved until renewed.
ALTER TABLE agent_capability_gap ADD COLUMN owner_identity_json LONGTEXT NULL;
CREATE TABLE agent_capability_gap_resolution (
 gap_id VARCHAR(36) PRIMARY KEY,
 agent_id VARCHAR(64) NOT NULL,
 agent_revision BIGINT NOT NULL,
 requirements_json LONGTEXT NOT NULL,
 linked_at BIGINT NOT NULL,
 resolved_at BIGINT NOT NULL DEFAULT 0,
 FOREIGN KEY(gap_id) REFERENCES agent_capability_gap(gap_id) ON DELETE CASCADE
);
