-- Preserve the guard for already accepted PR tasks. Freeze the event's recorded consumer epoch;
-- do not infer current authority, clear historical floors, change states, leases or attempt counts.
-- Prior attempts bind to the same event and fail closed if no longer its current task.
INSERT INTO agent_run_admission(run_id,provider_id,subject_id,scope_key,authority_epoch)
 SELECT DISTINCT t.run_id,'review',e.event_id,e.scope_key,e.lease_epoch
 FROM agent_review_event e
 JOIN agent_api_task t ON t.task_id=e.task_id
 WHERE t.run_id IS NOT NULL AND e.import_id IS NULL;
INSERT INTO agent_run_admission(run_id,provider_id,subject_id,scope_key,authority_epoch)
 SELECT DISTINCT t.run_id,'review',e.event_id,e.scope_key,e.lease_epoch
 FROM agent_review_execution x
 JOIN agent_review_event e ON e.event_id=x.event_id
 JOIN agent_api_task t ON t.task_id=x.task_id
 WHERE t.run_id IS NOT NULL AND e.import_id IS NULL
 AND NOT EXISTS(SELECT 1 FROM agent_run_admission a WHERE a.run_id=t.run_id);
