package org.streamagent.worker.tools;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Cluster-wide admission. Never holds a database transaction while calling a tool. */
@Component
@EnabledRole("worker")
public class ToolConcurrency {
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ToolConcurrencySettings settings;
    private final ExecutionTelemetry telemetry;
    public ToolConcurrency(JdbcTemplate db,DurableStore store,ToolConcurrencySettings settings,ExecutionTelemetry telemetry) {
        this.db=db;this.store=store;this.settings=settings;this.telemetry=telemetry;
    }
    public Permit acquire(DurableStore.Run run,String callId,String tool,long deadlineNanos) {
        requireNoTransaction();
        if(callId==null || !callId.matches("[0-9a-f-]{36}") || tool==null || !tool.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid tool permit identity");
        var result=new AtomicReference<Permit>();
        // Admissions use capacity -> Session; releases use capacity only. No cancellation path takes this lock.
        store.transaction(()-> {
            lockCapacity();
            boolean active=store.fenced(run,()-> {
                if(db.queryForObject("SELECT COUNT(*) FROM agent_tool_call WHERE call_id=? AND run_id=? AND execution_epoch=? AND tool_name=? AND status='STARTED'",Integer.class,callId,run.id(),run.epoch(),tool)!=1)
                    throw new IllegalStateException("tool call is not eligible for admission");
                String tenant=db.queryForObject("SELECT tenant_id FROM agent_session WHERE session_id=?",String.class,run.sessionId());
                String tenantKey=TextTerms.hash(tenant==null?"":tenant),toolKey=TextTerms.hash(tool);
                long at=store.now();
                db.update("DELETE FROM agent_tool_permit WHERE lease_until<=?",at);
                // Locking read observes the latest commits, including releases under MySQL REPEATABLE READ.
                var live=db.queryForList("SELECT call_id,tenant_key,tool_key FROM agent_tool_permit WHERE lease_until>? FOR UPDATE",at);
                if(live.stream().anyMatch(row->callId.equals(row.get("call_id"))))reject("duplicate");
                if(live.size()>=settings.maxConcurrent())reject("global");
                if(live.stream().filter(row->tenantKey.equals(row.get("tenant_key"))).count()>=settings.maxTenantConcurrent())reject("tenant");
                if(live.stream().filter(row->toolKey.equals(row.get("tool_key"))).count()>=settings.maxToolConcurrent())reject("tool");
                long beforeClock=System.nanoTime();
                long checkedAt=store.now();
                long remaining=deadlineNanos-System.nanoTime();
                if(remaining<=0 || Thread.currentThread().isInterrupted())throw new CancellationException("tool admission expired or interrupted");
                // Planning budgets are <=60s. Reject malformed callers rather than creating unbounded crash leases.
                if(remaining>TimeUnit.SECONDS.toNanos(60))throw new IllegalArgumentException("tool permit deadline exceeds budget");
                long until=checkedAt+TimeUnit.NANOSECONDS.toMillis(deadlineNanos-beforeClock)+1+settings.expiryGraceMs();
                String token=UUID.randomUUID().toString();
                db.update("INSERT INTO agent_tool_permit(call_id,permit_token,run_id,execution_epoch,tenant_key,tool_key,lease_until) VALUES(?,?,?,?,?,?,?)",
                    callId,token,run.id(),run.epoch(),tenantKey,toolKey,until);
                result.set(new Permit(callId,token));
            });
            if(!active)throw new CancellationException("tool admission fenced");
            return null;
        });
        telemetry.event("agent.tool.admission","accepted");return result.get();
    }
    private void reject(String reason) {
        telemetry.event("agent.tool.admission",reason+"_limited");
        throw new ToolFailure("tool_capacity_exceeded",false);
    }
    private void lockCapacity() {
        if(db.queryForList("SELECT lock_id FROM agent_tool_capacity_lock WHERE lock_id=1 FOR UPDATE").size()!=1)
            throw new IllegalStateException("tool capacity lock missing");
    }
    private static void requireNoTransaction() {
        if(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("tool invocation cannot hold an outer database transaction");
    }
    public final class Permit implements AutoCloseable {
        private final String callId,token;
        private boolean closed;
        private Permit(String callId,String token){this.callId=callId;this.token=token;}
        @Override public synchronized void close() {
            requireNoTransaction();
            if(closed)return;
            final int removed;
            try {
                removed=store.transaction(()-> {
                    // Serialize secondary-index changes with admission's expiry scan to avoid InnoDB gap-lock cycles.
                    lockCapacity();return db.update("DELETE FROM agent_tool_permit WHERE call_id=? AND permit_token=?",callId,token);
                });
            }catch(RuntimeException failure){telemetry.event("agent.tool.release","error");throw failure;}
            // A failed/ambiguous commit may be retried safely with the same fenced token.
            closed=true;telemetry.event("agent.tool.release",removed==0?"absent":"released");
        }
    }
}
