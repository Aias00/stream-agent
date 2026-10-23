package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import java.util.*;

/** Callers hold the Session row lock; all changes and events join their authorization transaction. */
final class AuthorizationFencing {
    private AuthorizationFencing(){}
    static void cancelRuns(JdbcTemplate db,DurableStore store,String session,String reason) {
        long at=store.now();
        var runs=db.queryForList("SELECT run_id FROM agent_run WHERE session_id=? AND status IN ('CREATED','RUNNING') ORDER BY run_id",String.class,session);
        for(String run:runs) {
            db.update("UPDATE agent_tool_call SET status='UNKNOWN',error_code=?,finished_at=? WHERE run_id=? AND status='STARTED'",reason,at,run);
            db.update("UPDATE agent_step SET status='CANCELLED',finished_at=?,updated_at=? WHERE run_id=? AND status='RUNNING'",at,at,run);
            db.update("UPDATE agent_run SET status='CANCELLED',execution_epoch=execution_epoch+1,finished_at=?,updated_at=? WHERE run_id=? AND status IN ('CREATED','RUNNING')",at,at,run);
            store.append(session,ServerEvent.newBuilder().setType("generation.cancelled").setGenerationId(run).setText(reason));
        }
    }
    static void session(JdbcTemplate db,DurableStore store,String session,String reason) {
        cancelRuns(db,store,session,reason);
        db.update("UPDATE agent_session SET connection_epoch=connection_epoch+1,connection_lease_until=0 WHERE session_id=?",session);
    }
    static int affected(JdbcTemplate db,DurableStore store,String predicate,Object[] args,String reason) {
        var lockArgs=new ArrayList<>(Arrays.asList(args));lockArgs.add(store.now());
        var sessions=db.queryForList("SELECT s.session_id FROM agent_session s WHERE "+predicate+" AND (s.connection_lease_until>? OR EXISTS (SELECT 1 FROM agent_run r WHERE r.session_id=s.session_id AND r.status IN ('CREATED','RUNNING'))) ORDER BY s.session_id FOR UPDATE",String.class,lockArgs.toArray());
        var active=db.queryForList("SELECT DISTINCT r.session_id FROM agent_run r JOIN agent_session s ON s.session_id=r.session_id WHERE "+predicate+" AND r.status IN ('CREATED','RUNNING') ORDER BY r.session_id",String.class,args);
        for(String session:active)cancelRuns(db,store,session,reason);
        for(int i=0;i<sessions.size();i+=250) {
            var batch=sessions.subList(i,Math.min(sessions.size(),i+250));
            db.update("UPDATE agent_session SET connection_epoch=connection_epoch+1,connection_lease_until=0 WHERE session_id IN ("+String.join(",",Collections.nCopies(batch.size(),"?"))+")",batch.toArray());
        }
        return sessions.size();
    }
}
