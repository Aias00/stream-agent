ALTER TABLE agent_document ADD COLUMN revision BIGINT NOT NULL DEFAULT 1;
ALTER TABLE agent_document ADD COLUMN content_format VARCHAR(32) NOT NULL DEFAULT 'text/plain';
ALTER TABLE agent_document ADD COLUMN index_version VARCHAR(64) NOT NULL DEFAULT 'bm25-v1:700:80';
ALTER TABLE agent_document ADD COLUMN original_content LONGTEXT;
ALTER TABLE agent_document ADD COLUMN updated_at BIGINT NOT NULL DEFAULT 0;
UPDATE agent_document SET updated_at=created_at;
