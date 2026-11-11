package org.streamagent.infrastructure.rpc;

import io.grpc.ManagedChannel;

import org.streamagent.infrastructure.observability.ExecutionTelemetry;

/** Gateway-facing contract; bootstrap owns the channel lifecycle. */
public interface GatewayRpcConnection {
    ManagedChannel channel();

    ExecutionTelemetry telemetry();
}
