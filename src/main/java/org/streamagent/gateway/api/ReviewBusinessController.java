package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.review.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
@RequestMapping("/api/v1/reviews")
public final class ReviewBusinessController {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ReviewNativeExecution execution;

    private final ReviewStore store;
    private final ReviewBusiness business;
    private final ReviewPublisher publisher;
    private final ReviewScheduleBridge schedules;
    private final ApiAccess access;
    private final ApiTransport transport;
    private final DatabaseTasks database;
    private final ReviewFollowups followups;
    private final ReviewLifecycle lifecycle;
    private final ReviewRecovery recovery;
    private final ReviewHistory history;
    private final ReviewControls controls;
    private final ReviewAdmission admission;
    private final ReviewRetention retention;

    public ReviewBusinessController(
            ReviewStore store,
            ReviewBusiness business,
            ReviewPublisher publisher,
            ReviewScheduleBridge schedules,
            ApiAccess access,
            ApiTransport transport,
            DatabaseTasks database,
            ReviewFollowups followups,
            ReviewLifecycle lifecycle,
            ReviewRecovery recovery,
            ReviewHistory history,
            ReviewControls controls,
            ReviewAdmission admission,
            ReviewRetention retention) {
        this.store = store;
        this.business = business;
        this.publisher = publisher;
        this.schedules = schedules;
        this.access = access;
        this.transport = transport;
        this.database = database;
        this.followups = followups;
        this.lifecycle = lifecycle;
        this.recovery = recovery;
        this.history = history;
        this.controls = controls;
        this.admission = admission;
        this.retention = retention;
    }

    public record Intake(String repository, long number, String kind) {}

    public record Reason(String reason) {}

    public record PreparationResume(String reason, String expected_head) {}

    public record InconclusiveContinuation(
            JsonNode reason,
            JsonNode expected_head,
            JsonNode source_ready,
            JsonNode expected_base) {}

    public record Answer(String response) {}

    public record Tick(String repository, String claim_token, boolean publish) {}

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private ApiAccess.Principal caller(ServerHttpRequest request, String scope) {
        return transport.authenticate(request, access, scope);
    }

    private String key(ServerHttpRequest request) {
        var keys = request.getHeaders().get("Idempotency-Key");
        if (keys == null || keys.size() != 1) throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        return keys.getFirst();
    }

    @GetMapping
    public Mono<List<Map<String, Object>>> list(
            ServerHttpRequest r,
            @RequestParam String repository,
            @RequestParam(defaultValue = "9223372036854775807") long before,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String supersession,
            @RequestParam(required = false) String preparation,
            @RequestParam(required = false) String reconciliation,
            @RequestParam(required = false) String continuation) {
        return database.call(
                () ->
                        store.list(
                                caller(r, "reviews:read"),
                                repository,
                                before,
                                limit,
                                new ReviewReadOnlyStatus.Filters(
                                        state,
                                        supersession,
                                        preparation,
                                        reconciliation,
                                        continuation)));
    }

    @GetMapping("/pressure")
    public Mono<Map<String, Object>> pressure(
            ServerHttpRequest r, @RequestParam String repository) {
        return database.call(() -> admission.status(caller(r, "reviews:read"), repository));
    }

    @PostMapping("/intake")
    public Mono<Map<String, Object>> intake(ServerHttpRequest r, @RequestBody Intake body) {
        return database.call(
                () ->
                        business.intake(
                                caller(r, "reviews:write"),
                                body.repository(),
                                body.number(),
                                body.kind()));
    }

    @GetMapping("/{event}")
    public Mono<Map<String, Object>> view(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> store.view(caller(r, "reviews:read"), event));
    }

    @GetMapping("/{event}/diagnostics")
    public Mono<Map<String, Object>> diagnostics(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> business.diagnostics(caller(r, "reviews:read"), event));
    }

    @PostMapping("/{event}/advance")
    public Mono<Map<String, Object>> advance(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> business.advance(caller(r, "reviews:write"), event));
    }

    @PostMapping("/{event}/rerun")
    public Mono<Map<String, Object>> rerun(
            ServerHttpRequest r, @PathVariable String event, @RequestBody Reason body) {
        return database.call(
                () -> business.rerun(caller(r, "reviews:write"), event, key(r), body.reason()));
    }

    @PostMapping("/{event}/answer")
    public Mono<Map<String, Object>> answer(
            ServerHttpRequest r, @PathVariable String event, @RequestBody Answer body) {
        return database.call(
                () -> business.answer(caller(r, "reviews:write"), event, key(r), body.response()));
    }

    @PostMapping("/{event}/stop")
    public Mono<Map<String, Object>> stop(
            ServerHttpRequest r, @PathVariable String event, @RequestBody Reason body) {
        return database.call(() -> business.stop(caller(r, "reviews:write"), event, body.reason()));
    }

    @PostMapping("/{event}/supplement")
    public Mono<Map<String, Object>> supplement(
            ServerHttpRequest r, @PathVariable String event, @RequestBody Reason body) {
        return database.call(
                () ->
                        controls.supplement(
                                caller(r, "reviews:write"), event, key(r), body.reason()));
    }

    public record AttentionStop(String attention_id, String reason) {}

    @PostMapping("/{event}/attention-stop")
    public Mono<Map<String, Object>> attentionStop(
            ServerHttpRequest r, @PathVariable String event, @RequestBody AttentionStop body) {
        return database.call(
                () ->
                        controls.stopAttention(
                                caller(r, "reviews:write"),
                                event,
                                body.attention_id(),
                                key(r),
                                body.reason()));
    }

    @PostMapping("/{event}/finish")
    public Mono<Map<String, Object>> finish(
            ServerHttpRequest r, @PathVariable String event, @RequestBody Reason body) {
        return database.call(
                () ->
                        controls.transition(
                                caller(r, "reviews:write"), event, "END", key(r), body.reason()));
    }

    @PostMapping("/{event}/resume")
    public Mono<Map<String, Object>> resume(
            ServerHttpRequest r, @PathVariable String event, @RequestBody Reason body) {
        return database.call(
                () ->
                        controls.transition(
                                caller(r, "reviews:write"),
                                event,
                                "RESUME",
                                key(r),
                                body.reason()));
    }

    @PostMapping("/{event}/publish")
    public Mono<Map<String, Object>> publish(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> publisher.publish(caller(r, "reviews:publish"), event));
    }

    @PostMapping("/{event}/reconcile")
    public Mono<Map<String, Object>> reconcile(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> publisher.reconcile(caller(r, "reviews:publish"), event));
    }

    @PostMapping("/{event}/ci-refresh")
    public Mono<Map<String, Object>> refresh(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> followups.refresh(caller(r, "reviews:write"), event));
    }

    @PostMapping("/{event}/retry")
    public Mono<Map<String, Object>> retry(
            ServerHttpRequest r, @PathVariable String event, @RequestBody Reason body) {
        return database.call(
                () -> recovery.retry(caller(r, "reviews:control"), event, key(r), body.reason()));
    }

    /** Narrow configured-work-key adapter. The ordinary reviews:control API stays unchanged. */
    @PostMapping("/{event}/native-retry")
    public Mono<Map<String, Object>> nativeRetry(
            ServerHttpRequest r, @PathVariable String event, @RequestBody Reason body) {
        return database.call(
                () -> {
                    var p = caller(r, "work:read");
                    if (execution == null) throw new ApiProblem(503, "LOCAL_EXECUTION_DISABLED");
                    return execution.retry(p, event, key(r), body.reason());
                });
    }

    @PostMapping("/{event}/native-resume")
    public Mono<Map<String, Object>> nativeResume(
            ServerHttpRequest r, @PathVariable String event, @RequestBody PreparationResume body) {
        return database.call(
                () -> {
                    var p = caller(r, "work:read");
                    if (execution == null) throw new ApiProblem(503, "LOCAL_EXECUTION_DISABLED");
                    return execution.resumePreparation(
                            p, event, key(r), body.reason(), body.expected_head());
                });
    }

    @PostMapping("/{event}/native-continue")
    public Mono<Map<String, Object>> nativeContinue(
            ServerHttpRequest r,
            @PathVariable String event,
            @RequestBody InconclusiveContinuation body) {
        return database.call(
                () -> {
                    var p = caller(r, "work:read");
                    if (execution == null) throw new ApiProblem(503, "LOCAL_EXECUTION_DISABLED");
                    var proof = body.source_ready();
                    var base = body.expected_base();
                    if (proof == null
                            || !proof.isBoolean()
                            || base != null && !base.isNull() && !base.isTextual())
                        throw new ApiProblem(400, "REVIEW_INVALID_SOURCE_PROOF");
                    return execution.continueInconclusive(
                            p,
                            event,
                            key(r),
                            body.reason() == null ? null : body.reason().textValue(),
                            body.expected_head() == null ? null : body.expected_head().textValue(),
                            proof.booleanValue(),
                            base == null ? null : base.textValue());
                });
    }

    @PostMapping("/{event}/source-refresh")
    public Mono<Map<String, Object>> sourceRefresh(
            ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> lifecycle.refresh(caller(r, "reviews:write"), event));
    }

    @PostMapping("/{event}/retire-evidence")
    public Mono<Map<String, Object>> retire(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> lifecycle.retireEvidence(caller(r, "reviews:write"), event));
    }

    @PostMapping("/{event}/expire-evidence")
    public Mono<Map<String, Object>> expire(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> retention.expire(caller(r, "reviews:control"), event));
    }

    @GetMapping("/{event}/history")
    public Mono<Map<String, Object>> history(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> history.inspect(caller(r, "reviews:read"), event));
    }

    @PostMapping("/{event}/history-nodes")
    public Mono<Map<String, Object>> historyNodes(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> history.reconcileNodes(caller(r, "reviews:migrate"), event));
    }

    @PostMapping("/{event}/history-workflow")
    public Mono<Map<String, Object>> historyWorkflow(
            ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> history.reconcileWorkflow(caller(r, "reviews:migrate"), event));
    }

    @PostMapping("/{event}/history-settle")
    public Mono<Map<String, Object>> settle(ServerHttpRequest r, @PathVariable String event) {
        return database.call(() -> history.settle(caller(r, "reviews:migrate"), event));
    }

    @PostMapping("/tick")
    public Mono<Map<String, Object>> tick(ServerHttpRequest r, @RequestBody Tick body) {
        return database.call(
                () ->
                        schedules.tick(
                                caller(r, "reviews:write"),
                                body.repository(),
                                body.claim_token(),
                                body.publish()));
    }
}
