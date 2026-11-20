package org.streamagent.worker.engine;

import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.security.TokenBudgetPolicy;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ModelUsageRetries;
import org.streamagent.worker.model.ModelCapacity;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** Proxy-thread admission uses the same fenced SQL capacity buckets as native calls. */
public final class ProxyModelAccounting {
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ModelCapacity capacity;
    private final TokenBudgetPolicy tokens;
    private final ModelUsageRetries retries;
    private final org.streamagent.domain.accounting.CostPolicy costs;

    public ProxyModelAccounting(
            JdbcTemplate db,
            DurableStore store,
            ModelCapacity capacity,
            TokenBudgetPolicy tokens,
            ModelUsageRetries retries) {
        this(db, store, capacity, tokens, retries, null);
    }

    public ProxyModelAccounting(
            JdbcTemplate db,
            DurableStore store,
            ModelCapacity capacity,
            TokenBudgetPolicy tokens,
            ModelUsageRetries retries,
            org.streamagent.domain.accounting.CostPolicy costs) {
        this.costs = costs;
        this.db = db;
        this.store = store;
        this.capacity = capacity;
        this.tokens = tokens;
        this.retries = retries;
    }

    public Call start(ExecutionContext context, RunModelProxy.Target target) {
        context.checkActive();
        var run = store.run(context.runId());
        if (run == null
                || run.epoch() != context.epoch()
                || !run.sessionId().equals(context.sessionId()))
            throw new java.util.concurrent.CancellationException("model proxy fenced");
        // Enforced token reservation requires a request estimator and tenant/run reservation first.
        // Never silently bypass it. Current deployments explicitly use accounting-only token mode.
        if (!tokens.observeOnlySession(run.sessionId()))
            throw new IllegalStateException("proxy requires observe-only token policy");
        String id = UUID.randomUUID().toString();
        String price = costs == null ? null : costs.model(target.route, target.model, "chat");
        var permit = new ModelCapacity.Permit[1];
        boolean accepted =
                store.fenced(
                        run,
                        () -> {
                            permit[0] = capacity.admit(run, id, target.route, target.bucket, 0);
                            db.update(
                                    "INSERT INTO"
                                        + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at,route_id,model_name,price_snapshot)"
                                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                                    id,
                                    run.id(),
                                    run.sessionId(),
                                    run.epoch(),
                                    "PROXY_CHAT",
                                    0,
                                    0,
                                    store.now(),
                                    target.route,
                                    target.model,
                                    price);
                        });
        if (!accepted) throw new java.util.concurrent.CancellationException("model proxy fenced");
        return new Call(id, run, permit[0]);
    }

    public final class Call {
        private final String id;
        private final DurableStore.Run run;
        private final ModelCapacity.Permit permit;
        private final AtomicBoolean closed = new AtomicBoolean();

        Call(String id, DurableStore.Run run, ModelCapacity.Permit permit) {
            this.id = id;
            this.run = run;
            this.permit = permit;
        }

        public Duration remaining() {
            return permit == null ? Duration.ofDays(1) : permit.remaining();
        }

        String diagnosticCallId() {
            return id;
        }

        private ProxyUsageParser.Usage persisted;

        public synchronized void record(ProxyUsageParser.Usage usage) {
            if (closed.get()
                    || usage == null
                    || !usage.valid()
                    || usage.input() == null && usage.output() == null
                    || usage.equals(persisted)) return;
            try {
                String cacheStatus = cacheStatus(usage);
                store.fenced(
                        run,
                        () ->
                                db.update(
                                        "UPDATE agent_model_usage SET"
                                            + " actual_input_tokens=?,actual_output_tokens=?,"
                                            + " cached_input_tokens=?,cache_write_input_tokens=?,"
                                            + " cache_usage_status=? WHERE call_id=? AND run_id=?"
                                            + " AND execution_epoch=?",
                                        usage.input(),
                                        usage.output(),
                                        usage.cacheRead(),
                                        usage.cacheWrite(),
                                        cacheStatus,
                                        id,
                                        run.id(),
                                        run.epoch()));
                persisted = usage;
            } catch (RuntimeException failure) {
                // Retry at stream cleanup; only a final validated snapshot may be compensated.
            }
        }

        public synchronized void finish(ProxyUsageParser.Usage usage) {
            if (closed.get()) return;
            try {
                if ((usage == null || !usage.valid()) && persisted != null) {
                    store.fenced(
                            run,
                            () ->
                                    db.update(
                                            "UPDATE agent_model_usage SET"
                                                + " actual_input_tokens=NULL,actual_output_tokens=NULL,"
                                                + " cached_input_tokens=NULL,cache_write_input_tokens=NULL,"
                                                + " cache_usage_status='INVALID' WHERE call_id=?"
                                                + " AND run_id=? AND execution_epoch=?",
                                            id,
                                            run.id(),
                                            run.epoch()));
                    persisted = null;
                }
                record(usage);
                if (persisted == null
                        && usage != null
                        && usage.valid()
                        && usage.input() != null
                        && usage.output() != null)
                    retries.defer(
                            id,
                            run.id(),
                            usage.input(),
                            usage.output(),
                            usage.cacheRead(),
                            usage.cacheWrite(),
                            cacheStatus(usage));
            } finally {
                closed.set(true);
                if (permit != null) permit.close();
            }
        }

        private static String cacheStatus(ProxyUsageParser.Usage usage) {
            if (usage.cacheRead() != null && usage.cacheWrite() != null) return "COMPLETE";
            if (usage.cacheRead() != null || usage.cacheWrite() != null) return "PARTIAL";
            return "UNKNOWN";
        }
    }
}
