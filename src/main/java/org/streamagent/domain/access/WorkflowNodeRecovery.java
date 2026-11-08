package org.streamagent.domain.access;

import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;

/** Retry only known terminal technical failures; never replay an uncertain write. Parent is locked. */
final class WorkflowNodeRecovery {
    private WorkflowNodeRecovery(){}
    static boolean schedule(JdbcTemplate db,Map<String,Object> parent,Map<String,Object> node,Map<String,Object> task,WorkflowBatch.Policy policy,long now,long deadline) {
        if(policy==null || !"RUNNING".equals(parent.get("status")))return false;
        String status=(String)task.get("status"),error=Objects.toString(task.get("error_code"),"EXECUTION_FAILED");
        boolean expired="CANCELLED".equals(status) && "TASK_DEADLINE_EXCEEDED".equals(error);
        if(!"FAILED".equals(status) && !expired && !("COMPLETED".equals(status) && "RESULT_SCHEMA_INVALID".equals(error)))return false;
        if(!expired && !Set.of("MODEL_UPSTREAM_ERROR","MODEL_RATE_LIMITED","MODEL_UPSTREAM_UNAVAILABLE","MODEL_FIRST_RESPONSE_TIMEOUT","MODEL_IDLE_TIMEOUT","MODEL_GENERATION_TIMEOUT","RESULT_SCHEMA_INVALID","RESULT_REPAIR_TIMEOUT").contains(error))return false;
        int attempt=((Number)node.get("attempt_no")).intValue();if(attempt+1>=policy.maxAttempts())return false;
        if(db.queryForObject("SELECT COUNT(*) FROM agent_tool_call WHERE run_id=? AND (status='UNKNOWN' OR is_write=1 AND status IN ('STARTED','COMPLETED'))",Integer.class,task.get("run_id"))>0)return false;
        long due=now+1000L*Math.min(300L,policy.backoffSeconds()*(1L<<attempt));if(due>=deadline)return false;
        long allocated=((Number)parent.get("allocated_tokens")).longValue(),tokens=((Number)node.get("max_tokens")).longValue();
        if(allocated>Long.MAX_VALUE-tokens || allocated+tokens>((Number)parent.get("max_tokens")).longValue())return false;
        db.update("UPDATE agent_api_workflow SET allocated_tokens=allocated_tokens+? WHERE workflow_id=?",tokens,parent.get("workflow_id"));parent.put("allocated_tokens",allocated+tokens);
        db.update("UPDATE agent_api_workflow_node SET status='WAITING',task_id=NULL,result_json=NULL,finished_at=0,attempt_no=attempt_no+1,next_attempt_at=?,error_code=? WHERE workflow_id=? AND node_id=?",due,error,parent.get("workflow_id"),node.get("node_id"));
        return true;
    }
}
