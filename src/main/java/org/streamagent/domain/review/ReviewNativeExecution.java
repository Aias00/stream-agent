package org.streamagent.domain.review;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.LocalExecutionGuard;
import org.streamagent.domain.access.*;

import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

/** Trusted native console/timer adapter. Principals always come from the original secret keys. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.local-execution.enabled",
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public final class ReviewNativeExecution {
    private record Invocation(
            ApiAccess.Principal caller,
            String repository,
            boolean automatic,
            boolean manualRetry,
            ApiAccess.Principal scheduler) {}

    private final ThreadLocal<Invocation> invocation = new ThreadLocal<>();
    private final ReviewStore store;
    private final ReviewBusiness business;
    private final ReviewScheduleBridge bridge;
    private final LocalExecutionGuard guard;
    private final Path workKey, scheduleKey;

    @Value("${agent.deployment.role:all}")
    private String role;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReviewNativePublication publication;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReviewRecovery recovery;

    private volatile String lastOutcome = "NOT_RUN";

    public ReviewNativeExecution(
            ReviewStore store,
            ReviewBusiness business,
            ReviewScheduleBridge bridge,
            LocalExecutionGuard guard,
            @Value("${agent.local-execution.work-key-file}") String workKey,
            @Value("${agent.local-execution.schedule-key-file}") String scheduleKey) {
        this.store = store;
        this.business = business;
        this.bridge = bridge;
        this.guard = guard;
        this.workKey = Path.of(workKey);
        this.scheduleKey = Path.of(scheduleKey);
    }

    private String secret(Path path) {
        try {
            return Files.readString(path).strip();
        } catch (Exception e) {
            throw new ApiProblem(503, "REVIEW_EXISTING_CREDENTIAL_UNAVAILABLE");
        }
    }

    private Map<String, Object> repository(String scope, String repo) {
        var r =
                store.rows(
                        "SELECT * FROM agent_review_repository WHERE scope_key=? AND repository=?"
                                + " AND enabled=TRUE",
                        scope,
                        ReviewStore.repository(repo));
        if (r.isEmpty()) throw new ApiProblem(404, "REVIEW_REPOSITORY_NOT_FOUND");
        return r.getFirst();
    }

    private ApiAccess.Principal authenticate(Map<String, Object> repo, Path key, String scope) {
        var p =
                store.access.authenticate(
                        secret(key),
                        scope,
                        (String) repo.get("business_tenant"),
                        (String) repo.get("business_subject"));
        if (!p.clientId().equals(repo.get("client_id"))
                || !ReviewStore.scope(p).equals(repo.get("scope_key")))
            throw new ApiProblem(403, "REVIEW_NATIVE_IDENTITY_DENIED");
        return p;
    }

    /** Called only by ReviewStore, on the same synchronous adapter thread. No scopes are added. */
    boolean authorize(ApiAccess.Principal p, String permission) {
        var active = invocation.get();
        if (active == null) return false;
        if (!active.caller().equals(p)
                || !(Set.of("reviews:read", "reviews:write", "reviews:publish").contains(permission)
                        || permission.equals("reviews:control") && active.manualRetry()))
            throw new ApiProblem(403, "REVIEW_NATIVE_SCOPE_DENIED");
        if (permission.equals("reviews:publish")) {
            if (!active.automatic() || publication == null)
                throw new ApiProblem(403, "REVIEW_NATIVE_SCOPE_DENIED");
            var scheduler = active.scheduler();
            if (scheduler == null
                    || !ReviewNativePublication.SCHEDULE_KEY.equals(scheduler.keyId())
                    || !p.clientId().equals(scheduler.clientId())
                    || !p.businessTenant().equals(scheduler.businessTenant())
                    || !p.businessSubject().equals(scheduler.businessSubject()))
                throw new ApiProblem(403, "REVIEW_NATIVE_PUBLICATION_IDENTITY_DENIED");
            store.access.requireKey(scheduler, "schedules:execute");
            publication.require(p, active.repository());
        }
        store.access.requireKey(p, "work:read");
        if (Set.of("reviews:write", "reviews:control").contains(permission))
            for (String s :
                    List.of(
                            "work:write",
                            "work:execute",
                            "tasks:create",
                            "tasks:read",
                            "work:report",
                            "context:read",
                            "context:write")) store.access.requireKey(p, s);
        var repo = store.config(p, active.repository());
        store.access.requireGrant(
                store.access.lockedClient(p.clientId()),
                (String) repo.get("capability_id"),
                (String) repo.get("capability_version"));
        return true;
    }

    private <T> T within(
            String scope, String repo, String actor, Function<ApiAccess.Principal, T> action) {
        return within(scope, repo, actor, false, action);
    }

    private <T> T within(
            String scope,
            String repo,
            String actor,
            boolean automatic,
            Function<ApiAccess.Principal, T> action) {
        return within(scope, repo, actor, automatic, false, null, action);
    }

    private <T> T within(
            String scope,
            String repo,
            String actor,
            boolean automatic,
            boolean manualRetry,
            ApiAccess.Principal authenticatedCaller,
            Function<ApiAccess.Principal, T> action) {
        return within(
                scope, repo, actor, automatic, manualRetry, authenticatedCaller, true, action);
    }

    private <T> T within(
            String scope,
            String repo,
            String actor,
            boolean automatic,
            boolean manualRetry,
            ApiAccess.Principal authenticatedCaller,
            boolean auditInvocation,
            Function<ApiAccess.Principal, T> action) {
        if (invocation.get() != null)
            throw new IllegalStateException("nested native review invocation");
        var configuration = repository(scope, repo);
        var p = authenticate(configuration, workKey, "work:read");
        // HTTP callers must first authenticate normally, then match the configured credential
        // exactly. Possessing another key of this application never enables this adapter.
        if (authenticatedCaller != null && !p.equals(authenticatedCaller))
            throw new ApiProblem(403, "REVIEW_NATIVE_IDENTITY_DENIED");
        guard.requireAdmission();
        var scheduler =
                automatic ? authenticate(configuration, scheduleKey, "schedules:execute") : null;
        invocation.set(
                new Invocation(p, ReviewStore.repository(repo), automatic, manualRetry, scheduler));
        try {
            store.authorized(
                    p,
                    "reviews:write",
                    () -> {
                        store.requireJava(p, repo);
                        if (auditInvocation)
                            store.audit(
                                    p,
                                    "NATIVE_EXECUTION",
                                    repo,
                                    Map.of(
                                            "actor",
                                            actor,
                                            "authority",
                                            "existing_work_key_and_capability",
                                            "publication",
                                            publication != null && publication.enabled()));
                        return null;
                    });
            return action.apply(p);
        } finally {
            invocation.remove();
        }
    }

    boolean nativePublication(ApiAccess.Principal p) {
        var active = invocation.get();
        return active != null && active.automatic() && active.caller().equals(p);
    }

    void requirePublicationEvent(ApiAccess.Principal p, Map<String, Object> event) {
        if (!nativePublication(p)) return;
        if (publication == null) throw new ApiProblem(403, "REVIEW_NATIVE_PUBLICATION_DISABLED");
        if (!invocation.get().repository().equals(event.get("repository")))
            throw new ApiProblem(403, "REVIEW_NATIVE_PUBLICATION_IDENTITY_DENIED");
        publication.event(p, event);
    }

    long publicationAfter() {
        return publication == null ? Long.MAX_VALUE : publication.after();
    }

    public Map<String, Object> futureConfiguration(String scope, String repo, String actor) {
        if (publication == null) throw new ApiProblem(503, "REVIEW_RESTORATION_UNAVAILABLE");
        return within(
                scope,
                repo,
                actor,
                p ->
                        store.authorized(
                                p,
                                "reviews:read",
                                () -> publication.configuration(p, ReviewStore.repository(repo))));
    }

    public Map<String, Object> configureFuture(
            String scope, String repo, String hash, String mode, String source, String actor) {
        if (publication == null) throw new ApiProblem(503, "REVIEW_RESTORATION_UNAVAILABLE");
        return within(
                scope,
                repo,
                actor,
                p ->
                        store.authorized(
                                p,
                                "reviews:write",
                                () ->
                                        publication.configure(
                                                p,
                                                ReviewStore.repository(repo),
                                                hash,
                                                mode,
                                                source,
                                                actor)));
    }

    public Map<String, Object> intake(
            String scope, String repo, long number, String kind, String actor) {
        return within(scope, repo, actor, p -> business.intake(p, repo, number, kind));
    }

    private String eventRepository(String scope, String id) {
        var rows =
                store.rows(
                        "SELECT repository,import_id FROM agent_review_event WHERE scope_key=? AND"
                                + " event_id=?",
                        scope,
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "REVIEW_EVENT_NOT_FOUND");
        if (rows.getFirst().get("import_id") != null)
            throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
        return (String) rows.getFirst().get("repository");
    }

    public Map<String, Object> advance(String scope, String id, String actor) {
        return within(
                scope,
                eventRepository(scope, id),
                actor,
                p -> {
                    var e = store.authorized(p, "reviews:read", () -> store.owned(p, id));
                    if (Set.of("RECOVERY_BLOCKED", "FAILED").contains(e.get("state")))
                        throw new ApiProblem(409, "REVIEW_EXPLICIT_RETRY_REQUIRED");
                    if ("PREPARATION_HELD".equals(e.get("state")))
                        throw new ApiProblem(409, "REVIEW_PREPARATION_RESUME_REQUIRED");
                    return business.advance(p, id);
                });
    }

    /** Explicit human retry only; neither timers nor ordinary native calls receive control. */
    public Map<String, Object> retry(
            String scope, String id, String key, String reason, String actor) {
        return retry(scope, id, key, reason, actor, null);
    }

    /** The machine route passes a principal authenticated by ApiTransport with work:read. */
    public Map<String, Object> retry(
            ApiAccess.Principal caller, String id, String key, String reason) {
        return retry(
                ReviewStore.scope(caller),
                id,
                key,
                reason,
                "native-work-key:" + caller.keyId(),
                caller);
    }

    public Map<String, Object> resumePreparation(
            ApiAccess.Principal caller, String id, String key, String reason, String expectedHead) {
        return withConfiguredWorkKey(
                caller,
                id,
                p ->
                        business.resumePreparation(
                                p,
                                id,
                                key,
                                reason,
                                expectedHead,
                                () -> recheckConfiguredWorkKey(p)));
    }

    public Map<String, Object> continueInconclusive(
            ApiAccess.Principal caller,
            String id,
            String key,
            String reason,
            String expectedHead,
            Boolean sourceReady,
            String expectedBase) {
        return withConfiguredWorkKey(
                caller,
                id,
                p ->
                        business.resumeInconclusive(
                                p,
                                id,
                                key,
                                reason,
                                expectedHead,
                                sourceReady,
                                expectedBase,
                                () -> recheckConfiguredWorkKey(p)));
    }

    private Map<String, Object> withConfiguredWorkKey(
            ApiAccess.Principal caller,
            String id,
            Function<ApiAccess.Principal, Map<String, Object>> action) {
        requireConfiguredWorkKey(caller);
        String scope = ReviewStore.scope(caller);
        String repo = eventRepository(scope, id);
        return within(
                scope,
                repo,
                "native-work-key:" + caller.keyId(),
                false,
                false,
                caller,
                false,
                action);
    }

    private void recheckConfiguredWorkKey(ApiAccess.Principal p) {
        guard.requireAdmission();
        requireConfiguredWorkKey(p);
    }

    private void requireConfiguredWorkKey(ApiAccess.Principal principal) {
        var configured =
                store.access.authenticateControlPlane(
                        secret(workKey),
                        "work:read",
                        principal.businessTenant(),
                        principal.businessSubject());
        if (!principal.equals(configured))
            throw new ApiProblem(403, "REVIEW_NATIVE_IDENTITY_DENIED");
    }

    private Map<String, Object> retry(
            String scope,
            String id,
            String key,
            String reason,
            String actor,
            ApiAccess.Principal caller) {
        if (recovery == null) throw new ApiProblem(503, "REVIEW_RECOVERY_UNAVAILABLE");
        return within(
                scope,
                eventRepository(scope, id),
                actor,
                false,
                true,
                caller,
                p ->
                        store.authorized(
                                p,
                                "reviews:control",
                                () -> {
                                    var receipt = recovery.retry(p, id, key, reason);
                                    var event = store.owned(p, id);
                                    // Replays can finish an undispatched successor, but cannot
                                    // advance a later
                                    // attempt or collect/recover a terminal task. Original
                                    // idempotency is retained.
                                    if (Objects.equals(
                                                    receipt.get("input_id"), event.get("input_id"))
                                            && event.get("task_id") == null
                                            && "DISPATCHING".equals(event.get("state")))
                                        business.advance(p, id);
                                    return Map.of("retry", receipt, "event", store.view(p, id));
                                }));
    }

    Map<String, Object> settleTerminal(String scope, String repo, String id, long activationFloor) {
        return within(
                scope,
                repo,
                "native-terminal-settlement",
                p -> business.settleTerminal(p, id, activationFloor));
    }

    public Map<String, Object> status() {
        var recent =
                store.rows(
                        "SELECT status,code FROM agent_application_schedule_run WHERE job_key LIKE"
                                + " 'reviews:%' ORDER BY created_at DESC LIMIT 1");
        boolean ready =
                guard.health()
                        .getStatus()
                        .equals(org.springframework.boot.actuate.health.Status.UP);
        // This is review status only; a failed consumer never changes shared platform readiness.
        var configured = store.rows("SELECT * FROM agent_review_repository WHERE enabled=TRUE");
        ready =
                ready
                        && !configured.isEmpty()
                        && configured.stream()
                                .allMatch(
                                        r ->
                                                store.admissionReady(
                                                        new ApiAccess.Principal(
                                                                (String) r.get("client_id"),
                                                                "",
                                                                Set.of(),
                                                                (String) r.get("business_tenant"),
                                                                (String) r.get("business_subject")),
                                                        (String) r.get("repository")));
        return Map.of(
                "enabled",
                true,
                "ready",
                ready,
                "timer",
                "ApplicationScheduleMaintenance",
                "consumer_role",
                role,
                "last_outcome",
                recent.isEmpty() ? lastOutcome : recent.getFirst().get("status"),
                "publication_enabled",
                publication != null && publication.enabled(),
                "historical_runs_held",
                true,
                "publication_after",
                publicationAfter(),
                "publication_policies",
                store.rows(
                        "SELECT repository,publication FROM agent_review_repository WHERE"
                                + " enabled=TRUE ORDER BY repository"),
                "schedules",
                store.rows(
                        "SELECT"
                            + " client_id,schedule_id,job_key,enabled,on_unknown,next_run_at,active_run"
                            + " FROM agent_application_schedule WHERE job_key LIKE 'reviews:%'"));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<RegisteredScheduleExecutor>
            registeredSchedules;

    /** Binary-compatible entry for old callers; all polling now belongs to the shared registry. */
    @Deprecated
    public void executeReady() {
        var executor = registeredSchedules == null ? null : registeredSchedules.getIfAvailable();
        if (executor != null) executor.executeReady();
    }

    /** Invoked only by the shared trusted schedule registry; the existing bridge owns the lease. */
    public void executeRegistered(String scope, String repo) {
        if (!Set.of("runtime-worker", "worker", "all").contains(role)) return;
        try {
            within(
                    scope,
                    repo,
                    "native-platform-timer",
                    true,
                    p -> {
                        var scheduler = invocation.get().scheduler();
                        boolean publish =
                                publication != null
                                        && store.authorized(
                                                p,
                                                "reviews:read",
                                                () -> publication.permitted(p, repo));
                        return bridge.tick(
                                scheduler, p, repo, UUID.randomUUID().toString(), publish);
                    });
            lastOutcome = "COMPLETED";
        } catch (ApiProblem rejected) {
            lastOutcome = rejected.code;
            throw rejected;
        } catch (RuntimeException unavailable) {
            lastOutcome = "NATIVE_TICK_UNAVAILABLE";
            throw unavailable;
        }
    }
}
