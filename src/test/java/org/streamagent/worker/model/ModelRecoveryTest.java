package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.*;

import java.time.Instant;

class ModelRecoveryTest {
    @Test
    void standardRetryAfterIsHonoredAndExcessiveWaitIsDeferred() {
        var now = Instant.parse("2026-11-10T10:00:00Z");
        var limited = ModelFailure.http(429, "4", now);
        assertEquals(4000, limited.retryAfterMillis());
        assertEquals(4000, ModelRecovery.delayMillis(limited, 0, 1000, 10000, 20000, 0));
        assertEquals(
                5000,
                ModelFailure.http(503, "Tue, 10 Nov 2026 10:00:05 GMT", now).retryAfterMillis());
        assertEquals(
                -1,
                ModelRecovery.delayMillis(
                        ModelFailure.http(429, "60", now), 0, 1000, 10000, 120000, 0));
        assertEquals(-1, ModelRecovery.delayMillis(limited, 0, 1000, 10000, 4000, 0));
        assertEquals(0, ModelFailure.http(429, "private-invalid", now).retryAfterMillis());
        assertEquals(0, ModelFailure.http(429, "-2", now).retryAfterMillis());
        assertTrue(
                ModelFailure.http(429, "999999999999999999999999999", now).retryAfterMillis()
                        > 10000);
    }

    @Test
    void boundedBackoffAndPermanentFailureClassification() {
        assertEquals(
                1000, ModelRecovery.delayMillis(ModelFailure.http(503), 0, 1000, 10000, 20000, 0));
        assertEquals(
                2000, ModelRecovery.delayMillis(ModelFailure.http(503), 1, 1000, 10000, 20000, 0));
        assertEquals(
                10000,
                ModelRecovery.delayMillis(ModelFailure.http(503), 10, 1000, 10000, 20000, .9));
        for (var kind : ModelFailure.Kind.values()) {
            var f = new ModelFailure(kind);
            if (java.util.Set.of(
                            "MODEL_AUTH_REJECTED",
                            "MODEL_REQUEST_REJECTED",
                            "MODEL_CONTENT_FILTERED",
                            "MODEL_OUTPUT_LIMIT",
                            "MODEL_GENERATION_TIMEOUT")
                    .contains(kind.name())) assertFalse(ModelRecovery.retryable(f));
            else assertTrue(ModelRecovery.retryable(f));
        }
        assertFalse(ModelRecovery.retryable(new java.util.concurrent.CancellationException()));
        var f = ModelFailure.http(503);
        f.addSuppressed(new IllegalStateException("cleanup"));
        assertFalse(ModelRecovery.retryable(f));
    }

    @Test
    void requestTransportFailureCanRecoverWithoutRetainingSecrets() {
        var f =
                new org.springframework.web.reactive.function.client.WebClientRequestException(
                        new java.net.ConnectException(),
                        org.springframework.http.HttpMethod.POST,
                        java.net.URI.create("https://private.invalid"),
                        new org.springframework.http.HttpHeaders());
        assertTrue(ModelRecovery.retryable(f));
        assertFalse(ModelFailure.find(f).toString().contains("private"));
    }
}
