package org.streamagent.domain.execution;

import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.model.ModelFailure;
import org.streamagent.infrastructure.observability.FailureDiagnostics;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Pure, business-independent decisions. Eligibility never supplies authority or replay proof. */
public final class RecoveryDecisions {
    private RecoveryDecisions() {}

    public enum Category {
        TRANSIENT_INFRASTRUCTURE("A technical dependency is temporarily unavailable."),
        CAPACITY_DEFERRED("Shared execution capacity is unavailable; wait for eligibility."),
        PERMISSION_REVOKED("Execution authority is absent or revoked."),
        INVALID_INPUT_RESULT("Input or result does not satisfy its frozen contract."),
        PERMANENT_EXECUTION("Execution cannot continue under the current contract."),
        CANCELLED_DEADLINE("Execution was cancelled or its deadline elapsed."),
        UNKNOWN_EXTERNAL_EFFECT(
                "An external effect requires query or reconciliation before retry."),
        OPERATOR_ATTENTION("Execution requires inspection before any further action.");

        private final String reason;

        Category(String reason) {
            this.reason = reason;
        }
    }

    public enum Stage {
        CLAIM,
        EXECUTION,
        CAPACITY,
        TERMINAL,
        RESULT_SETTLEMENT,
        LEASE_RECOVERY,
        BUSINESS_RECOVERY
    }

    public enum Action {
        WAIT,
        RETRY_SAME_RUN,
        RETRY_NEW_TASK,
        TERMINAL,
        CANCEL,
        RECONCILE,
        ATTENTION
    }

    public enum Effects {
        NONE,
        COMPLETED,
        UNKNOWN
    }

    /** Trusted adapters expose structural codes, never exception text or provider payloads. */
    public interface CodedFailure {
        String recoveryCode();

        Category recoveryCategory();
    }

    public record Failure(
            String code, Category category, String reason, String causeClass, String location) {
        public Failure {
            if (code == null || !code.matches("[A-Za-z][A-Za-z0-9_.:-]{0,127}"))
                throw new IllegalArgumentException("invalid structural failure code");
            Objects.requireNonNull(category);
            // Reasons are a finite deployment-owned vocabulary, even for trusted coded adapters.
            reason = category.reason;
            causeClass = symbol(causeClass, 240);
            location =
                    location != null
                                    && location.length() <= 380
                                    && location.matches("[A-Za-z0-9_.$#<>:-]*")
                            ? location
                            : "";
        }
    }

    public record Decision(
            Failure failure,
            Action action,
            boolean retryEligible,
            long nextRetryAt,
            boolean terminal,
            boolean attention) {
        public Decision {
            Objects.requireNonNull(failure);
            Objects.requireNonNull(action);
            if (nextRetryAt < 0
                    || retryEligible
                            != Set.of(Action.WAIT, Action.RETRY_SAME_RUN, Action.RETRY_NEW_TASK)
                                    .contains(action)
                    || !retryEligible && nextRetryAt != 0)
                throw new IllegalArgumentException("inconsistent recovery decision");
        }
    }

    public static Failure code(String code, Category category) {
        return new Failure(code, category, "", "", "");
    }

    public static Failure classify(Throwable error) {
        Objects.requireNonNull(error);
        var diagnostics = FailureDiagnostics.describe(error);
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Failure selected = null;
        // Select the deepest structural code. Wrappers and free-form messages cannot replace it.
        for (int i = 0; error != null && i < 32 && seen.add(error); i++, error = error.getCause()) {
            if (error instanceof CodedFailure coded)
                selected = code(coded.recoveryCode(), coded.recoveryCategory());
            else if (error instanceof ApiProblem p)
                selected =
                        code(
                                p.code,
                                p.status == 401 || p.status == 403
                                        ? Category.PERMISSION_REVOKED
                                        : p.status == 429
                                                ? Category.CAPACITY_DEFERRED
                                                : p.status >= 500
                                                        ? Category.TRANSIENT_INFRASTRUCTURE
                                                        : Category.INVALID_INPUT_RESULT);
            else if (error instanceof EngineEvent.Failure f)
                selected =
                        code(
                                f.publicCode(),
                                switch (f.code()) {
                                    case STARTUP, EXITED, OOM -> Category.TRANSIENT_INFRASTRUCTURE;
                                    case BACKPRESSURE -> Category.CAPACITY_DEFERRED;
                                    case DEADLINE -> Category.CANCELLED_DEADLINE;
                                    case PROTOCOL -> Category.INVALID_INPUT_RESULT;
                                    case EXTENSION -> Category.PERMANENT_EXECUTION;
                                    case STOP_FAILED -> Category.OPERATOR_ATTENTION;
                                });
            else if (error instanceof CancellationException)
                selected = code("EXECUTION_CANCELLED", Category.CANCELLED_DEADLINE);
            else {
                var model = ModelFailure.find(error);
                if (model != null) selected = forCode(model.code());
            }
        }
        if (selected == null) selected = code("EXECUTION_FAILED", Category.OPERATOR_ATTENTION);
        return new Failure(
                selected.code(),
                selected.category(),
                "",
                diagnostics.getOrDefault("error.root_class", ""),
                diagnostics.getOrDefault("error.source", ""));
    }

    /** Known platform codes only. Business-specific policy stays in its adapter. */
    public static Failure forCode(String code) {
        Category category =
                switch (code) {
                    case "MODEL_UPSTREAM_ERROR",
                            "MODEL_RATE_LIMITED",
                            "MODEL_UPSTREAM_UNAVAILABLE",
                            "MODEL_FIRST_RESPONSE_TIMEOUT",
                            "MODEL_IDLE_TIMEOUT",
                            "EXECUTION_LEASE_EXPIRED",
                            "EXECUTION_ENGINE_STARTUP",
                            "EXECUTION_ENGINE_EXITED",
                            "EXECUTION_ENGINE_OOM" ->
                            Category.TRANSIENT_INFRASTRUCTURE;
                    case "MODEL_CAPACITY_EXCEEDED",
                            "TENANT_EXECUTION_CAPACITY",
                            "EXECUTION_CAPACITY_DEFERRED",
                            "EXECUTION_ENGINE_BACKPRESSURE" ->
                            Category.CAPACITY_DEFERRED;
                    case "MODEL_AUTH_REJECTED",
                            "api_authorization_revoked",
                            "session_revoked",
                            "api_scope_revoked",
                            "api_client_revoked" ->
                            Category.PERMISSION_REVOKED;
                    case "MODEL_REQUEST_REJECTED",
                            "CONTEXT_BUDGET_EXCEEDED",
                            "RESULT_SCHEMA_INVALID",
                            "CONTEXT_RESOURCE_DELETED",
                            "EXECUTION_ENGINE_PROTOCOL" ->
                            Category.INVALID_INPUT_RESULT;
                    case "MODEL_CONTENT_FILTERED",
                            "MODEL_OUTPUT_LIMIT",
                            "EXECUTION_ENGINE_EXTENSION" ->
                            Category.PERMANENT_EXECUTION;
                    case "TASK_DEADLINE_EXCEEDED",
                            "api_deadline_exceeded",
                            "MODEL_CAPACITY_WAIT_EXPIRED",
                            "MODEL_GENERATION_TIMEOUT",
                            "EXECUTION_ENGINE_DEADLINE",
                            "EXECUTION_CANCELLED",
                            "client_interrupt",
                            "application_cancel",
                            "api_cancelled" ->
                            Category.CANCELLED_DEADLINE;
                    case "EXTERNAL_EFFECT_UNKNOWN" -> Category.UNKNOWN_EXTERNAL_EFFECT;
                    default -> Category.OPERATOR_ATTENTION;
                };
        return code(code, category);
    }

    public static Decision terminal(Failure failure, Effects effects) {
        if (effects != Effects.NONE || failure.category() == Category.UNKNOWN_EXTERNAL_EFFECT)
            return new Decision(failure, Action.RECONCILE, false, 0, true, true);
        var action =
                failure.category() == Category.CANCELLED_DEADLINE
                        ? Action.CANCEL
                        : Set.of(Category.OPERATOR_ATTENTION, Category.CAPACITY_DEFERRED)
                                        .contains(failure.category())
                                ? Action.ATTENTION
                                : Action.TERMINAL;
        return new Decision(failure, action, false, 0, true, action == Action.ATTENTION);
    }

    /** Capacity waiting is eligible only with the existing effect-free preparation proof. */
    public static Decision waitForCapacity(Failure failure, boolean safe, long nextRetryAt) {
        if (!safe || nextRetryAt <= 0 || failure.category() != Category.CAPACITY_DEFERRED)
            return terminal(failure, Effects.NONE);
        return new Decision(failure, Action.WAIT, true, nextRetryAt, false, false);
    }

    /** The store supplies its locked preparation/model/output/tool proofs and unchanged ceiling. */
    public static Decision lease(
            boolean safe, int attempts, int ceiling, Effects effects, long now) {
        if (attempts < 0 || ceiling < 0 || ceiling > 10)
            throw new IllegalArgumentException("invalid lease retry history");
        var failure = forCode("EXECUTION_LEASE_EXPIRED");
        if (safe && effects == Effects.NONE && attempts < ceiling)
            return new Decision(failure, Action.RETRY_SAME_RUN, true, now, false, false);
        if (effects != Effects.NONE) return terminal(failure, effects);
        return new Decision(failure, Action.ATTENTION, false, 0, true, true);
    }

    /**
     * Platform-wide default for whether creating a fresh successor task is eligible when external
     * effects are proven absent. Business adapters may narrow this policy, never widen it to
     * permission, permanent, unknown-effect or attention categories.
     */
    public static boolean platformAllowsSuccessor(Failure failure) {
        if (failure == null) return false;
        return switch (failure.category()) {
            case TRANSIENT_INFRASTRUCTURE, CAPACITY_DEFERRED -> true;
            case CANCELLED_DEADLINE ->
                    Set.of(
                                    "TASK_DEADLINE_EXCEEDED",
                                    "MODEL_CAPACITY_WAIT_EXPIRED",
                                    "MODEL_GENERATION_TIMEOUT",
                                    "EXECUTION_ENGINE_DEADLINE")
                            .contains(failure.code());
            case INVALID_INPUT_RESULT -> "RESULT_SCHEMA_INVALID".equals(failure.code());
            default -> false;
        };
    }

    /**
     * Tighter platform ceiling for failures prone to deterministic repeat on the same frozen input.
     */
    public static int recommendedSuccessorCeiling(Failure failure, int businessCeiling) {
        if (businessCeiling < 0)
            throw new IllegalArgumentException("invalid successor retry ceiling");
        if (failure != null && "EXECUTION_ENGINE_OOM".equals(failure.code()))
            return Math.min(businessCeiling, 1);
        return businessCeiling;
    }

    /** Existing business retry policy can only narrow safety; never overrides uncertain effects. */
    public static Decision successor(
            Failure failure,
            boolean policyAllows,
            int attempts,
            int ceiling,
            Effects effects,
            long retryAt) {
        if (attempts < 0 || ceiling < 0 || ceiling > 32)
            throw new IllegalArgumentException("invalid successor retry history");
        if (effects != Effects.NONE || failure.category() == Category.UNKNOWN_EXTERNAL_EFFECT)
            return terminal(failure, effects);
        if (policyAllows
                && attempts < ceiling
                && retryAt > 0
                && !Set.of(
                                Category.PERMISSION_REVOKED,
                                Category.PERMANENT_EXECUTION,
                                Category.OPERATOR_ATTENTION)
                        .contains(failure.category()))
            return new Decision(failure, Action.RETRY_NEW_TASK, true, retryAt, true, false);
        return terminal(failure, effects);
    }

    private static String symbol(String text, int max) {
        return text != null && text.length() <= max && text.matches("[A-Za-z0-9_.$]*") ? text : "";
    }
}
