package org.streamagent.bootstrap.deployment;

import io.grpc.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public final class InternalRpcAuth {
    private static final Metadata.Key<String> KEY =
            Metadata.Key.of("x-agent-service-key", Metadata.ASCII_STRING_MARSHALLER);

    private InternalRpcAuth() {}

    public static ServerInterceptor server(String secret) {
        return new ServerInterceptor() {
            public <Q, S> ServerCall.Listener<Q> interceptCall(
                    ServerCall<Q, S> call, Metadata headers, ServerCallHandler<Q, S> next) {
                String supplied = headers.get(KEY);
                if (!secret.isEmpty()
                        && (supplied == null
                                || !MessageDigest.isEqual(
                                        secret.getBytes(StandardCharsets.UTF_8),
                                        supplied.getBytes(StandardCharsets.UTF_8)))) {
                    call.close(
                            Status.UNAUTHENTICATED.withDescription(
                                    "internal authentication required"),
                            new Metadata());
                    return new ServerCall.Listener<>() {};
                }
                return next.startCall(call, headers);
            }
        };
    }

    public static ClientInterceptor client(String secret) {
        return new ClientInterceptor() {
            public <Q, S> ClientCall<Q, S> interceptCall(
                    MethodDescriptor<Q, S> method, CallOptions options, Channel channel) {
                return new ForwardingClientCall.SimpleForwardingClientCall<>(
                        channel.newCall(method, options)) {
                    @Override
                    public void start(Listener<S> listener, Metadata headers) {
                        if (!secret.isEmpty()) headers.put(KEY, secret);
                        super.start(listener, headers);
                    }
                };
            }
        };
    }
}
