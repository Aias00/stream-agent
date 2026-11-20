package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Reserve before sending; provider usage is captured in memory and flushed only on the worker. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
public class ModelBudget {
    public static class Exceeded extends IllegalStateException {
        public Exceeded(String message) {
            super(message);
        }
    }

    /** Optional model work was skipped before admission so the main answer keeps its budget. */
    public static class AuxiliarySkipped extends IllegalStateException {
        public AuxiliarySkipped(String message) {
            super(message);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.infrastructure.persistence.ModelUsageRetries usageRetries;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TokenBudgetPolicy tokenBudgetPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.persistence.ModelRouteJournal routes;

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    static DurableStore.Run currentRun() {
        var scope = CURRENT.get();
        return scope == null ? null : scope.run;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry meters;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TenantGovernance governance;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.admin.AgentConfiguration configuration;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.SessionSecurity security;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.context.Skills skills;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ModelCapacity capacity;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.accounting.CostPolicy costs;

    private final JdbcTemplate db;
    private final DurableStore store;
    private final ModelSettings settings;

    public ModelBudget(JdbcTemplate db, DurableStore store, ModelSettings settings) {
        this.db = db;
        this.store = store;
        this.settings = settings;
    }

    /**
     * Worker eligibility check, before claiming a run; disabled routes still verify the shared
     * switch.
     */
    public void requireModelConfiguration() {
        if (capacity != null) capacity.checkConfiguration();
    }

    /** Skills.open executes before model reservation, so it must also explicitly permit replay. */
    public final boolean replaySafeBeforeModelAdmission() {
        return getClass() == ModelBudget.class
                && (skills == null || skills.replaySafeBeforeModelAdmission());
    }

    /**
     * Auxiliary model work shares the current run's admission and closes its upstream before
     * release.
     */
    public Scope.Turn auxiliaryTurn(DurableStore.Run run) {
        var scope = CURRENT.get();
        if (scope == null
                || !scope.run.id().equals(run.id())
                || !scope.run.sessionId().equals(run.sessionId())
                || scope.run.epoch() != run.epoch())
            throw new IllegalStateException("auxiliary model call requires the owning run budget");
        return scope.auxiliaryTurn();
    }

    public Scope open(DurableStore.Run run) {
        if (CURRENT.get() != null) throw new IllegalStateException("nested model budget scope");
        var permissions = security == null ? null : security.openRunPermissions(run);
        org.streamagent.domain.admin.AgentConfiguration.Scope policy = null;
        org.streamagent.domain.context.Skills.Scope skillScope = null;
        try {
            policy = configuration == null ? null : configuration.openForSession(run.sessionId());
            skillScope = skills == null ? null : skills.open(run);
            var scope = new Scope(run, policy, permissions, skillScope);
            CURRENT.set(scope);
            return scope;
        } catch (RuntimeException ex) {
            if (skillScope != null) skillScope.close();
            if (policy != null) policy.close();
            if (permissions != null) permissions.close();
            throw ex;
        }
    }

    public static Ticket reserve(int input, int output, String kind) {
        return reserve(input, output, kind, "default", "default", null);
    }

    public static Ticket reserve(int input, int output, String kind, String route, String bucket) {
        return reserve(input, output, kind, route, bucket, null);
    }

    public static Ticket reserve(
            int input, int output, String kind, String route, String bucket, String model) {
        if (input < 0 || output < 0 || (long) input + output > Integer.MAX_VALUE)
            throw new IllegalArgumentException("invalid model token reservation");
        var scope = CURRENT.get();
        return scope == null
                ? new Ticket(null)
                : scope.reserve(input, output, kind, route, bucket, model);
    }

    static Ticket route(Ticket ticket, ModelSettings selected) {
        var scope = CURRENT.get();
        if (scope != null && scope.ownerRoutes() != null && ticket.id != null)
            try {
                var policy = org.streamagent.domain.admin.AgentConfiguration.current();
                scope.ownerRoutes()
                        .admitted(
                                ticket.id,
                                scope.run,
                                policy == null ? "" : policy.id(),
                                selected.getRouteId(),
                                selected.getProvider(),
                                selected.getChatModel(),
                                selected.getProtocol());
                ticket.routeRecorded = true;
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(ModelBudget.class)
                        .warn(
                                "Model route admission evidence unavailable run_id={}",
                                scope.run.id());
            }
        return ticket;
    }

    public static boolean enforcesTokenBudget() {
        var scope = CURRENT.get();
        return scope == null || !scope.observeOnly;
    }

    public record Usage(
            long input, long output, Long cachedInput, Long cacheWrite, String cacheStatus) {
        public Usage(long input, long output) {
            this(input, output, null, null, "UNKNOWN");
        }
    }

    private static Long count(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0
                ? node.longValue()
                : null;
    }

    private static Usage reported(JsonNode usage, long in, long out) {
        JsonNode read = usage.path("prompt_tokens_details").path("cached_tokens");
        if (read.isMissingNode()) read = usage.path("input_tokens_details").path("cached_tokens");
        if (read.isMissingNode()) read = usage.path("prompt_cache_hit_tokens");
        if (read.isMissingNode()) read = usage.path("cache_read_input_tokens");
        JsonNode write = usage.path("cache_write_input_tokens");
        Long cached = count(read), written = count(write);
        boolean invalid =
                (!read.isMissingNode() && cached == null)
                        || (!write.isMissingNode() && written == null)
                        || cached != null && cached > in
                        || written != null && written > in
                        || cached != null && written != null && cached > in - written;
        if (invalid) return new Usage(in, out, null, null, "INVALID");
        return new Usage(
                in,
                out,
                cached,
                written,
                cached != null && written != null
                        ? "COMPLETE"
                        : cached == null && written == null ? "UNKNOWN" : "PARTIAL");
    }

    public static final class Ticket {
        final String id;
        private boolean routeRecorded, routeFlushed, routeCompleted, routeFailed;
        private long routeFirst, routeEnd;

        synchronized void routeText(String text) {
            if (routeEnd == 0 && routeFirst == 0 && !text.isEmpty())
                routeFirst = System.currentTimeMillis();
        }

        synchronized void routeCompleted() {
            if (routeEnd == 0 && !routeFailed) routeCompleted = true;
        }

        synchronized void routeFailed() {
            if (routeEnd == 0) routeFailed = true;
        }

        synchronized void routeEnded() {
            if (routeEnd == 0) routeEnd = System.currentTimeMillis();
        }

        private volatile Usage reported;
        private final ModelUsageDetails usageDetails = new ModelUsageDetails();
        private Usage persisted;
        private boolean sealed, subscribed, terminated, retired;
        private ModelCapacity.Permit permit;
        private org.reactivestreams.Subscription upstream;

        Ticket(String id) {
            this.id = id;
        }

        /**
         * The owning worker reserves once; reactive callbacks only touch this in-memory lifecycle.
         */
        synchronized java.time.Duration start() {
            // Standalone protocol adapters have no admission to reuse. Budgeted requests do.
            if (retired || sealed || id != null && subscribed)
                throw new IllegalStateException("model_request_unavailable_or_resubscribed");
            subscribed = true;
            return permit == null ? null : permit.remaining();
        }

        java.time.Duration remaining() {
            return permit == null ? null : permit.remaining();
        }

        void attached(org.reactivestreams.Subscription source) {
            synchronized (this) {
                if (!retired && !sealed) {
                    upstream = source;
                    return;
                }
            }
            source.cancel();
            throw new IllegalStateException("model_request_already_released");
        }

        synchronized void terminated() {
            terminated = true;
            upstream = null;
        }

        private synchronized boolean isTerminated() {
            return terminated;
        }

        private void release() {
            org.reactivestreams.Subscription source;
            synchronized (this) {
                retired = true;
                sealed = true;
                source = upstream;
                upstream = null;
            }
            // Never hold this monitor while JDBC runs: a Netty terminal may arrive concurrently.
            try {
                if (source != null) source.cancel();
            } finally {
                if (permit != null) permit.close();
            }
        }

        public synchronized void usage(JsonNode usage) {
            if (sealed) return;
            if (usage.path("prompt_tokens").isIntegralNumber()
                    && usage.path("completion_tokens").isIntegralNumber()
                    && usage.path("prompt_tokens").canConvertToLong()
                    && usage.path("completion_tokens").canConvertToLong()) {
                long in = usage.path("prompt_tokens").asLong(),
                        out = usage.path("completion_tokens").asLong();
                if (in >= 0 && out >= 0) reported = reported(usageDetails.merge(usage), in, out);
            }
        }

        private synchronized void seal() {
            sealed = true;
        }
    }

    public final class Scope implements AutoCloseable {
        private org.streamagent.infrastructure.persistence.ModelRouteJournal ownerRoutes() {
            return routes;
        }

        final DurableStore.Run run;
        final org.streamagent.domain.admin.AgentConfiguration.Scope policy;
        final org.streamagent.domain.security.SessionSecurity.PermissionScope permissions;
        final org.streamagent.domain.context.Skills.Scope skillScope;
        final int maxRunTokens;
        final boolean observeOnly;
        final long mainTurnHeadroom;
        boolean auxiliary;
        boolean closed, finished;
        final List<Ticket> tickets = new ArrayList<>();

        Scope(
                DurableStore.Run run,
                org.streamagent.domain.admin.AgentConfiguration.Scope policy,
                org.streamagent.domain.security.SessionSecurity.PermissionScope permissions,
                org.streamagent.domain.context.Skills.Scope skillScope) {
            this.skillScope = skillScope;
            this.run = run;
            this.policy = policy;
            this.permissions = permissions;
            var current = org.streamagent.domain.admin.AgentConfiguration.current();
            observeOnly =
                    tokenBudgetPolicy != null
                            && tokenBudgetPolicy.observeOnlySession(run.sessionId());
            maxRunTokens =
                    current == null
                            ? settings.getMaxRunTokens()
                            : Math.min(settings.getMaxRunTokens(), current.maxRunTokens());
            // Named routes inherit these deployment ceilings. Match CompatibleModels' effective
            // limits.
            int input =
                    current == null
                            ? settings.getMaxInputTokens()
                            : Math.min(settings.getMaxInputTokens(), current.maxInputTokens());
            int output =
                    current == null
                            ? settings.getMaxOutputTokens()
                            : Math.min(settings.getMaxOutputTokens(), current.maxOutputTokens());
            mainTurnHeadroom = (long) input + output;
        }

        Ticket reserve(
                int input, int output, String kind, String route, String bucket, String model) {
            if (closed || finished)
                throw new IllegalStateException("model budget already finalized");
            if (org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive())
                throw new IllegalStateException(
                        "model invocation cannot hold an outer database transaction");
            releaseTerminated();
            var ticket = new Ticket(UUID.randomUUID().toString());
            String selected = model == null ? settings.getChatModel() : model;
            if (selected == null || selected.isBlank()) selected = "unknown";
            final String modelName = selected;
            final String price = costs == null ? null : costs.model(route, modelName, kind);
            java.util.function.Supplier<Boolean> reservation =
                    () ->
                            store.fenced(
                                    run,
                                    () -> {
                                        Long used =
                                                db.queryForObject(
                                                        "SELECT COALESCE(SUM(reserved_tokens),0)"
                                                                + " FROM agent_model_usage WHERE"
                                                                + " run_id=?",
                                                        Long.class,
                                                        run.id());
                                        // Keep the check inside the fenced reservation, before
                                        // tenant/model admission or usage writes.
                                        if (!observeOnly
                                                && auxiliary
                                                && used + input + output + mainTurnHeadroom
                                                        > maxRunTokens)
                                            throw new AuxiliarySkipped(
                                                    "auxiliary model call would consume main"
                                                            + " generation budget");
                                        if (!observeOnly && used + input + output > maxRunTokens)
                                            throw new Exceeded(
                                                    "run token reservation budget exceeded");
                                        if (governance != null)
                                            governance.reserve(
                                                    run.sessionId(),
                                                    (long) input + output,
                                                    store.now());
                                        if (capacity != null)
                                            ticket.permit =
                                                    capacity.admit(
                                                            run,
                                                            ticket.id,
                                                            route,
                                                            bucket,
                                                            (long) input + output);
                                        db.update(
                                                "INSERT INTO"
                                                    + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at,route_id,model_name,price_snapshot)"
                                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                                                ticket.id,
                                                run.id(),
                                                run.sessionId(),
                                                run.epoch(),
                                                kind,
                                                input,
                                                input + output,
                                                store.now(),
                                                route,
                                                modelName,
                                                price);
                                    });
            boolean active =
                    governance == null
                            ? reservation.get()
                            : governance.session(run.sessionId(), reservation);
            if (!active)
                throw new java.util.concurrent.CancellationException("model budget fenced");
            tickets.add(ticket);
            if (meters != null)
                meters.counter("agent.model.tokens", "type", "reserved", "kind", kind)
                        .increment(input + output);
            return ticket;
        }

        private void releaseTerminated() {
            releaseTickets(true);
        }

        /**
         * Called only by the worker, after its turn stream has been closed, before executing tools.
         */
        public void releaseTurn() {
            releaseTickets(false);
        }

        /** Declared before the stream resource so its cleanup follows stream cancellation. */
        public Turn turn() {
            return new Turn(false);
        }

        private Turn auxiliaryTurn() {
            if (closed || finished || auxiliary)
                throw new IllegalStateException("auxiliary model turn unavailable");
            auxiliary = true;
            return new Turn(true);
        }

        public final class Turn implements AutoCloseable {
            private final boolean auxiliaryTurn;
            private boolean released;

            private Turn(boolean auxiliaryTurn) {
                this.auxiliaryTurn = auxiliaryTurn;
            }

            @Override
            public void close() {
                if (!released)
                    try {
                        releaseTurn();
                    } finally {
                        if (auxiliaryTurn) auxiliary = false;
                        released = true;
                    }
            }
        }

        private void releaseTickets(boolean terminatedOnly) {
            RuntimeException failure = null;
            for (var ticket : tickets)
                if (!terminatedOnly || ticket.isTerminated())
                    try {
                        ticket.release();
                        flushRoute(ticket);
                    } catch (RuntimeException ex) {
                        if (failure == null) failure = ex;
                        else failure.addSuppressed(ex);
                    }
            if (failure != null) throw failure;
        }

        private void flushRoute(Ticket ticket) {
            if (routes == null || !ticket.routeRecorded || ticket.routeFlushed) return;
            String state;
            long first, end;
            synchronized (ticket) {
                if (!ticket.retired && !ticket.terminated) return;
                state =
                        ticket.routeFailed
                                ? "FAILED"
                                : ticket.routeCompleted ? "COMPLETED" : "CANCELLED";
                first = ticket.routeFirst;
                end = ticket.routeEnd == 0 ? store.now() : ticket.routeEnd;
            }
            try {
                routes.finished(ticket.id, state, first, end);
                ticket.routeFlushed = true;
            } catch (RuntimeException failure) {
                org.slf4j.LoggerFactory.getLogger(ModelBudget.class)
                        .warn(
                                "Model route completion evidence unavailable run_id={} call_id={}",
                                run.id(),
                                ticket.id);
            }
        }

        /**
         * POC observations only: never reserve/admit after the engine already invoked its model.
         */
        public void engineEvent(
                org.streamagent.domain.execution.EngineEvent event,
                org.streamagent.domain.model.ExecutionSelection.ModelBinding model) {
            if (CURRENT.get() != this)
                throw new IllegalStateException("engine accounting requires owning worker scope");
            if (closed || finished)
                throw new IllegalStateException("model budget already finalized");
            int attempt;
            String purpose;
            if (event instanceof org.streamagent.domain.execution.EngineEvent.ModelStarted call) {
                attempt = call.attempt();
                purpose = call.purpose();
            } else if (event
                    instanceof org.streamagent.domain.execution.EngineEvent.ModelCompleted call) {
                attempt = call.attempt();
                purpose = call.purpose();
            } else throw new IllegalArgumentException("not an engine accounting event");
            String id =
                    UUID.nameUUIDFromBytes(
                                    (run.id() + ":" + run.epoch() + ":engine:" + attempt)
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                            .toString();
            boolean written =
                    store.fenced(
                            run,
                            () -> {
                                if (event
                                        instanceof
                                        org.streamagent.domain.execution.EngineEvent.ModelStarted) {
                                    db.update(
                                            "INSERT INTO"
                                                + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at,route_id,model_name)"
                                                + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                                            id,
                                            run.id(),
                                            run.sessionId(),
                                            run.epoch(),
                                            purpose.equals("chat")
                                                    ? "ENGINE_REPORTED"
                                                    : "ENGINE_COMPACT",
                                            0,
                                            0,
                                            store.now(),
                                            model == null ? null : model.route(),
                                            model == null ? null : model.model());
                                } else if (event
                                        instanceof
                                        org.streamagent.domain.execution.EngineEvent.ModelCompleted
                                                call) {
                                    // Pi input excludes cache reads/writes. Our total input
                                    // includes both.
                                    Long total = null;
                                    if (call.input() != null
                                            && call.cacheRead() != null
                                            && call.cacheWrite() != null)
                                        try {
                                            total =
                                                    Math.addExact(
                                                            Math.addExact(
                                                                    call.input(), call.cacheRead()),
                                                            call.cacheWrite());
                                        } catch (ArithmeticException ignored) {
                                            /* unknown, never wrap */
                                        }
                                    int changed =
                                            db.update(
                                                    "UPDATE agent_model_usage SET"
                                                        + " actual_input_tokens=?,actual_output_tokens=?,cached_input_tokens=?,cache_write_input_tokens=?,cache_usage_status=?"
                                                        + " WHERE call_id=? AND run_id=? AND"
                                                        + " execution_epoch=?",
                                                    total,
                                                    call.output(),
                                                    call.cacheRead(),
                                                    call.cacheWrite(),
                                                    total == null ? "UNKNOWN" : "COMPLETE",
                                                    id,
                                                    run.id(),
                                                    run.epoch());
                                    if (changed != 1)
                                        throw new IllegalStateException(
                                                "engine model attempt missing");
                                }
                            });
            if (!written)
                throw new java.util.concurrent.CancellationException("engine usage fenced");
        }

        public void finish() {
            finished = true;
            for (var ticket : tickets) ticket.seal();
            releaseTurn();
            flush();
        }

        public void flush() {
            if (org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive())
                throw new IllegalStateException("usage flush requires committed standalone writes");
            for (var ticket : tickets) {
                flushRoute(ticket);
                var usage = ticket.reported;
                if (usage != null && !usage.equals(ticket.persisted)) {
                    db.update(
                            "UPDATE agent_model_usage SET"
                                + " actual_input_tokens=?,actual_output_tokens=?,cached_input_tokens=?,cache_write_input_tokens=?,cache_usage_status=?"
                                + " WHERE call_id=? AND run_id=?",
                            usage.input(),
                            usage.output(),
                            usage.cachedInput(),
                            usage.cacheWrite(),
                            usage.cacheStatus(),
                            ticket.id,
                            run.id());
                    ticket.persisted = usage;
                }
            }
        }

        @Override
        public void close() {
            if (closed) return;
            closed = true;
            for (var ticket : tickets) ticket.seal();
            CURRENT.remove();
            RuntimeException failure = null;
            try {
                releaseTurn();
            } catch (RuntimeException ex) {
                failure = ex;
            }
            try {
                if (skillScope != null) skillScope.close();
            } catch (RuntimeException ex) {
                if (failure == null) failure = ex;
                else failure.addSuppressed(ex);
            }
            try {
                if (policy != null) policy.close();
            } catch (RuntimeException ex) {
                if (failure == null) failure = ex;
                else failure.addSuppressed(ex);
            }
            try {
                if (permissions != null) permissions.close();
            } catch (RuntimeException ex) {
                if (failure == null) failure = ex;
                else failure.addSuppressed(ex);
            }
            try {
                flush();
            } catch (RuntimeException ex) {
                if (meters != null)
                    meters.counter("agent.model.usage.persistence", "outcome", "write_error")
                            .increment();
                org.slf4j.LoggerFactory.getLogger(ModelBudget.class)
                        .warn(
                                "Usage persistence failed run_id={} error_detail={}",
                                run.id(),
                                org.streamagent.infrastructure.observability.FailureDiagnostics
                                        .describe(ex));
                for (var ticket : tickets) {
                    var usage = ticket.reported;
                    if (usage != null && !usage.equals(ticket.persisted)) {
                        boolean deferred =
                                usageRetries != null
                                        && usageRetries.defer(
                                                ticket.id,
                                                run.id(),
                                                usage.input(),
                                                usage.output(),
                                                usage.cachedInput(),
                                                usage.cacheWrite(),
                                                usage.cacheStatus());
                        if (!deferred)
                            org.slf4j.LoggerFactory.getLogger(ModelBudget.class)
                                    .warn(
                                            "Usage compensation unavailable run_id={} call_id={}",
                                            run.id(),
                                            ticket.id);
                    }
                }
                if (failure == null) failure = ex;
                else failure.addSuppressed(ex);
            } finally {
                // Provider reporting and persistence are separate facts, even when the database is
                // unavailable.
                if (meters != null)
                    for (var ticket : tickets) {
                        var usage = ticket.reported;
                        if (usage == null) meters.counter("agent.model.usage.missing").increment();
                        else {
                            meters.counter(
                                            "agent.model.tokens",
                                            "type",
                                            "actual_input",
                                            "kind",
                                            "all")
                                    .increment(usage.input());
                            meters.counter(
                                            "agent.model.tokens",
                                            "type",
                                            "actual_output",
                                            "kind",
                                            "all")
                                    .increment(usage.output());
                        }
                    }
            }
            if (failure != null) throw failure;
        }
    }
}
