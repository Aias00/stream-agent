package org.streamagent.infrastructure.rpc;

import io.grpc.Metadata;
import io.grpc.Status;

/** Runtime identity rejection is distinct from internal RPC credentials or transport failures. */
public final class IdentityFailure {
    private IdentityFailure() {}

    private static final Metadata.Key<String> REQUIRED =
            Metadata.Key.of("stream-agent-identity-required", Metadata.ASCII_STRING_MARSHALLER);

    public static RuntimeException rejected() {
        var trailers = new Metadata();
        trailers.put(REQUIRED, "1");
        return Status.UNAUTHENTICATED
                .withDescription("current identity requires verification")
                .asRuntimeException(trailers);
    }

    public static boolean matches(Throwable failure) {
        var trailers = Status.trailersFromThrowable(failure);
        return Status.fromThrowable(failure).getCode() == Status.Code.UNAUTHENTICATED
                && trailers != null
                && "1".equals(trailers.get(REQUIRED));
    }
}
