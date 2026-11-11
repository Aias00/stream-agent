package org.streamagent.domain.model;

/** A requested upstream frame timed out; downstream backpressure does not run this clock. */
public final class ModelStreamTimeout extends java.util.concurrent.TimeoutException {
    private final boolean firstResponse;

    public ModelStreamTimeout(boolean firstResponse) {
        super(firstResponse ? "model stream first response timeout" : "model stream idle timeout");
        this.firstResponse = firstResponse;
    }

    public ModelFailure.Kind kind() {
        return firstResponse
                ? ModelFailure.Kind.MODEL_FIRST_RESPONSE_TIMEOUT
                : ModelFailure.Kind.MODEL_IDLE_TIMEOUT;
    }
}
