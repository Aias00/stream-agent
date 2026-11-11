package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.grpc.*;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.rpc.IdentityFailure;

class IdentityFailureTest {
    @Test
    void requiresBothRuntimeMarkerAndUnauthenticatedStatus() {
        var rejection = IdentityFailure.rejected();
        assertTrue(IdentityFailure.matches(rejection));
        assertTrue(IdentityFailure.matches(new RuntimeException("wrapped", rejection)));
        assertFalse(
                IdentityFailure.matches(
                        Status.UNAUTHENTICATED
                                .withDescription("internal service credentials rejected")
                                .asRuntimeException()));
        var trailers = Status.trailersFromThrowable(rejection);
        assertFalse(IdentityFailure.matches(Status.UNAVAILABLE.asRuntimeException(trailers)));
        assertFalse(IdentityFailure.matches(Status.PERMISSION_DENIED.asRuntimeException()));
        assertFalse(IdentityFailure.matches(Status.FAILED_PRECONDITION.asRuntimeException()));
    }
}
