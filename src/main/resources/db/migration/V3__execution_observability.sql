ALTER TABLE agent_run ADD trace_parent VARCHAR(55) NOT NULL DEFAULT '';
ALTER TABLE agent_run ADD started_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_run ADD first_output_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_run ADD finished_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_run ADD text_characters BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_run ADD audio_bytes BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_step ADD started_at BIGINT NOT NULL DEFAULT 0;
ALTER TABLE agent_step ADD finished_at BIGINT NOT NULL DEFAULT 0;
CREATE INDEX run_summary ON agent_run(created_at, status);
