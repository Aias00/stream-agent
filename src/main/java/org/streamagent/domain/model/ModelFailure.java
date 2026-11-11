package org.streamagent.domain.model;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

/** Public, finite failure categories. Never retain provider messages, bodies or reasoning. */
public final class ModelFailure extends IllegalStateException {
    public enum Kind {
        MODEL_UPSTREAM_ERROR,
        MODEL_RATE_LIMITED,
        MODEL_UPSTREAM_UNAVAILABLE,
        MODEL_AUTH_REJECTED,
        MODEL_REQUEST_REJECTED,
        MODEL_OUTPUT_LIMIT,
        MODEL_CONTENT_FILTERED,
        MODEL_FIRST_RESPONSE_TIMEOUT,
        MODEL_IDLE_TIMEOUT,
        MODEL_GENERATION_TIMEOUT
    }

    private final Kind kind;
    private final int httpStatus;
    private final long retryAfterMillis;

    public ModelFailure(Kind kind) {
        this(kind, 0);
    }

    private ModelFailure(Kind kind, int status) {
        this(kind, status, 0);
    }

    private ModelFailure(Kind kind, int status, long retryAfterMillis) {
        super(Objects.requireNonNull(kind).name());
        this.kind = kind;
        this.httpStatus = status;
        this.retryAfterMillis = retryAfterMillis;
    }

    public long retryAfterMillis() {
        return retryAfterMillis;
    }

    public static ModelFailure http(int status, String retryAfter, java.time.Instant now) {
        var failure = http(status);
        return new ModelFailure(
                failure.kind, failure.httpStatus, ModelRecovery.retryAfter(retryAfter, now));
    }

    public String code() {
        return kind.name();
    }

    public int httpStatus() {
        return httpStatus;
    }

    public static ModelFailure http(int status) {
        return new ModelFailure(
                status == 429
                        ? Kind.MODEL_RATE_LIMITED
                        : status == 401 || status == 403
                                ? Kind.MODEL_AUTH_REJECTED
                                : status >= 500
                                        ? Kind.MODEL_UPSTREAM_UNAVAILABLE
                                        : Kind.MODEL_REQUEST_REJECTED,
                status >= 100 && status <= 599 ? status : 0);
    }

    public static ModelFailure upstream(JsonNode error) {
        // Match only structural codes, never infer categories by searching a provider message.
        var codes = List.of(error.path("type").asText(""), error.path("code").asText(""));
        if (codes.stream()
                .anyMatch(Set.of("429", "rate_limit_error", "rate_limit_exceeded")::contains))
            return new ModelFailure(Kind.MODEL_RATE_LIMITED);
        if (codes.stream()
                .anyMatch(
                        Set.of("503", "overloaded_error", "server_error", "service_unavailable")
                                ::contains))
            return new ModelFailure(Kind.MODEL_UPSTREAM_UNAVAILABLE);
        if (codes.stream()
                .anyMatch(
                        Set.of(
                                        "401",
                                        "403",
                                        "authentication_error",
                                        "permission_error",
                                        "invalid_api_key")
                                ::contains)) return new ModelFailure(Kind.MODEL_AUTH_REJECTED);
        return new ModelFailure(Kind.MODEL_UPSTREAM_ERROR);
    }

    public static ModelFailure find(Throwable failure) {
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (int i = 0;
                failure != null && i < 32 && seen.add(failure);
                i++, failure = failure.getCause()) {
            if (failure instanceof ModelFailure model) return model;
            if (failure
                    instanceof
                    org.springframework.web.reactive.function.client.WebClientRequestException)
                return new ModelFailure(Kind.MODEL_UPSTREAM_UNAVAILABLE);
            if (failure instanceof ModelProtocolViolation)
                return new ModelFailure(Kind.MODEL_UPSTREAM_ERROR);
            if (failure instanceof ModelStreamTimeout timeout)
                return new ModelFailure(timeout.kind());
        }
        return null;
    }
}
