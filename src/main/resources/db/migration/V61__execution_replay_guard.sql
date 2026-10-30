ALTER TABLE agent_run ADD COLUMN recovery_mode VARCHAR(16) NOT NULL DEFAULT 'UNSTARTED';

-- Older workers did not record whether extension or model preparation had begun.
-- Previously requeued work is equally ambiguous and must not silently execute again.
UPDATE agent_run SET recovery_mode='UNKNOWN'
WHERE status='RUNNING' OR (status='CREATED' AND execution_epoch>0);
