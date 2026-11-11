package org.streamagent.domain.model;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Set;

/**
 * Shared finite technical failures; authorization, cancellation and unknown writes are separate
 * gates.
 */
public final class ModelRecovery {
    private ModelRecovery() {}

    private static final Set<String> TRANSIENT =
            Set.of(
                    "MODEL_UPSTREAM_ERROR",
                    "MODEL_RATE_LIMITED",
                    "MODEL_UPSTREAM_UNAVAILABLE",
                    "MODEL_FIRST_RESPONSE_TIMEOUT",
                    "MODEL_IDLE_TIMEOUT");

    public static boolean transientFailure(String code) {
        return TRANSIENT.contains(code);
    }

    public static boolean retryable(Throwable error) {
        var failure = ModelFailure.find(error);
        return failure != null
                && error.getSuppressed().length == 0
                && transientFailure(failure.code());
    }

    /** Parse only the standard header. Excessive waits defer recovery instead of retrying early. */
    static long retryAfter(String value, Instant now) {
        if (value == null || value.length() > 128) return 0;
        try {
            String text = value.trim();
            if (text.matches("[0-9]+")) {
                var seconds = new java.math.BigInteger(text);
                return seconds.min(java.math.BigInteger.valueOf(Long.MAX_VALUE / 1000)).longValue()
                        * 1000;
            }
            Instant date =
                    ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0, Duration.between(now, date).toMillis());
        } catch (RuntimeException invalid) {
            return 0;
        }
    }

    /** -1 means the current execution cannot safely wait; the durable parent may recover later. */
    public static long delayMillis(
            Throwable error, int attempt, long base, long maximum, long remaining, double jitter) {
        if (attempt < 0 || attempt > 30 || base < 1 || maximum < base || jitter < 0 || jitter >= 1)
            throw new IllegalArgumentException("invalid model retry policy");
        if (!retryable(error)) return -1;
        long exponential =
                base > maximum / (1L << attempt)
                        ? maximum
                        : Math.min(maximum, base * (1L << attempt));
        long local = Math.min(maximum, exponential + (long) (exponential * .25 * jitter));
        long delay = Math.max(local, ModelFailure.find(error).retryAfterMillis());
        return delay > maximum || delay >= remaining ? -1 : delay;
    }
}
