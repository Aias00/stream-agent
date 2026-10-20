package org.streamagent;

import io.grpc.*;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

@Component
public class GrpcTransport {
    private final Server server;
    private final ManagedChannel channel;
    private final org.streamagent.observability.ExecutionTelemetry telemetry;
    public GrpcTransport(@Value("${agent.grpc.port:9090}") int port, org.streamagent.durable.DurableStore store, org.streamagent.durable.RunWorker worker, org.streamagent.output.OutputLog log, org.streamagent.output.AudioStorage blobs, TransportSettings settings, org.streamagent.observability.ExecutionTelemetry telemetry) throws IOException {
        this.telemetry=telemetry;
        server = io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
            .forAddress(new java.net.InetSocketAddress("127.0.0.1", port))
            .keepAliveTime(settings.grpcKeepaliveMs(), TimeUnit.MILLISECONDS)
            .keepAliveTimeout(settings.grpcKeepaliveTimeoutMs(), TimeUnit.MILLISECONDS)
            .permitKeepAliveTime(settings.grpcKeepaliveMs(), TimeUnit.MILLISECONDS).permitKeepAliveWithoutCalls(false)
            .maxInboundMessageSize(66560).addService(new SessionRuntime(store,worker,log,blobs,settings,telemetry)).build().start();
        channel = ManagedChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext()
            .keepAliveTime(settings.grpcKeepaliveMs(), TimeUnit.MILLISECONDS)
            .keepAliveTimeout(settings.grpcKeepaliveTimeoutMs(), TimeUnit.MILLISECONDS).keepAliveWithoutCalls(false)
            .maxInboundMessageSize(settings.queueBytes()).build();
    }
    org.streamagent.observability.ExecutionTelemetry telemetry(){return telemetry;}
    ManagedChannel channel() { return channel; }
    @PreDestroy void close() throws InterruptedException {
        channel.shutdownNow(); server.shutdownNow();
        channel.awaitTermination(3, TimeUnit.SECONDS); server.awaitTermination(3, TimeUnit.SECONDS);
    }
}
