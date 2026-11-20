package org.streamagent.domain.review;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.execution.TerminalRunHints;

import java.util.Set;
import java.util.LinkedHashMap;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Advisory committed-run wakeups plus an independent bounded SQL catch-up. */
@Component
@ConditionalOnProperty(name={"agent.local-execution.enabled", "agent.api.enabled",
        "agent.api.work-items-enabled", "agent.api.review-business-enabled"}, havingValue="true")
public final class ReviewTerminalSettlement implements TerminalRunHints {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ReviewTerminalSettlement.class);
    private final ReviewStore store;
    private final ReviewNativeExecution nativeExecution;
    private final ScheduledThreadPoolExecutor executor;
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicBoolean pending = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final String role;
    private final long floor;
    private String cursor = "";
    // Accessed only by the dispatcher thread. Bound memory even for a large broken backlog.
    private final LinkedHashMap<String, Long> cooldown = new LinkedHashMap<>();

    public ReviewTerminalSettlement(ReviewStore store, ReviewNativeExecution nativeExecution,
            @Value("${agent.deployment.role:all}") String role,
            @Value("${agent.local-execution.admit-after:0}") long floor) {
        this.store = store;
        this.nativeExecution = nativeExecution;
        this.role = role;
        this.floor = floor;
        this.executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "review-terminal-settlement");
            t.setDaemon(true);
            return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
    }

    @PostConstruct void start() {
        if (Set.of("runtime-worker", "worker", "all").contains(role)) {
            executor.scheduleWithFixedDelay(this::sweepSafely, 0, 15, TimeUnit.SECONDS);
            LOG.info("review_terminal_settlement_started role={} catchup_ms=15000 batch_limit=32",role);
        }
    }

    @Override public void committed() {
        if(closed.get() || !Set.of("runtime-worker","worker","all").contains(role))return;
        pending.set(true);
        if(!queued.compareAndSet(false,true))return;
        try {executor.execute(() -> {
            try {
                int passes=0;
                do {pending.set(false);if(!closed.get())sweepSafely();}
                while(pending.get() && !closed.get() && ++passes<4);
            } finally {
                queued.set(false);
                if(pending.get() && !closed.get())committed();
            }
        });}catch(RejectedExecutionException stopping){queued.set(false);}
    }

    private void sweepSafely() {
        if (closed.get()) return;
        try { sweep(); }
        catch (RuntimeException failure) { LOG.warn("review_terminal_sweep category=SWEEP_UNAVAILABLE code={} error_class={}",reason(failure),failure.getClass().getSimpleName()); }
    }

    private java.util.List<java.util.Map<String,Object>> candidates() {
        // Stable rotating cursor bounds each pass and prevents a malformed candidate from
        // starving its neighbours. Eligibility is rechecked under the event lease.
        return store.rows("SELECT e.event_id,e.scope_key,e.repository FROM agent_review_event e"
                + " JOIN agent_review_repository p ON p.scope_key=e.scope_key AND p.repository=e.repository AND p.enabled=TRUE"
                + " JOIN agent_review_consumer c ON c.repository=e.repository AND c.scope_key=e.scope_key AND c.owner='JAVA'"
                + " JOIN agent_api_task t ON t.task_id=e.task_id AND t.client_id=p.client_id"
                + " JOIN agent_run r ON r.run_id=t.run_id AND r.session_id=t.session_id"
                + " JOIN agent_api_session_scope b ON b.session_id=t.session_id AND b.client_id=t.client_id AND b.business_tenant=p.business_tenant AND b.business_subject=p.business_subject"
                + " JOIN agent_review_execution x ON x.event_id=e.event_id AND x.task_id=e.task_id AND x.input_id=e.input_id AND x.attempt_id=e.attempt_id"
                + " WHERE e.event_id>? AND e.state='RUNNING' AND e.import_id IS NULL AND e.created_at>? AND r.created_at>?"
                + " AND r.status IN ('COMPLETED','FAILED','CANCELLED')"
                + " AND (r.status<>'COMPLETED' OR t.result_status IN ('VALIDATED','INVALID'))"
                + " AND x.attempt_no=(SELECT MAX(y.attempt_no) FROM agent_review_execution y WHERE y.event_id=e.event_id)"
                + " ORDER BY e.event_id LIMIT 32", cursor, floor, floor);
    }

    private void sweep() {
        var rows=candidates();
        if(rows.isEmpty() && !cursor.isEmpty()){cursor="";rows=candidates();}
        if(rows.isEmpty())return;
        for (var row : rows) {
            if (closed.get()) return;
            cursor = (String) row.get("event_id");
            long now = System.nanoTime();
            Long next = cooldown.get(cursor);
            if (next != null && now - next < 0) continue;
            try {
                var result=nativeExecution.settleTerminal((String) row.get("scope_key"),
                        (String) row.get("repository"), cursor, floor);
                cooldown.remove(cursor);
                String state=java.util.Objects.toString(result.get("state"),"UNKNOWN");
                LOG.info("review_terminal_settlement event={} outcome={}",cursor,Set.of("DONE","FAILED","WAITING","RECOVERING","RECOVERY_BLOCKED","SUPERSEDED").contains(state)?state:"NO_CHANGE");
            } catch (RuntimeException failure) {
                cooldown.put(cursor, now + TimeUnit.SECONDS.toNanos(60));
                while (cooldown.size() > 1024)
                    cooldown.remove(cooldown.keySet().iterator().next());
                LOG.info("review_terminal_settlement event={} category=DEFERRED code={} error_class={}",cursor,reason(failure),failure.getClass().getSimpleName());
            }
        }
    }

    private static String reason(RuntimeException failure) {
        return failure instanceof org.streamagent.domain.access.ApiProblem p && p.code.matches("[A-Z][A-Z0-9_]{0,63}")?p.code:"SETTLEMENT_UNAVAILABLE";
    }

    @PreDestroy void close() {
        closed.set(true);
        executor.shutdownNow();
    }
}
