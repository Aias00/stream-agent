-- Engine attempts share physical-resource cleanup with tool sandboxes, but not tool permits.
ALTER TABLE agent_sandbox_execution ADD engine_key VARCHAR(128) NULL;
CREATE UNIQUE INDEX sandbox_execution_engine ON agent_sandbox_execution(engine_key);
