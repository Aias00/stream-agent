package org.streamagent;

import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.*;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.boot.actuate.health.*;
import org.streamagent.deployment.*;
import org.streamagent.observability.ExecutionTelemetry;
import java.io.*;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Component("grpc")
public class GrpcTransport implements HealthIndicator {
    private final Server server;
    private final ManagedChannel channel;
    private final SessionRuntime runtime;
    private final ExecutionTelemetry telemetry;
    public GrpcTransport(@Value("${agent.grpc.port:9090}")int port,org.streamagent.durable.DurableStore store,
        org.streamagent.output.OutputLog log,org.streamagent.output.AudioStorage blobs,TransportSettings settings,
        ExecutionTelemetry telemetry,DeploymentSettings deployment,GrpcSettings grpc,org.streamagent.security.SessionSecurity security,
        @Value("${spring.datasource.url}")String database,RuntimeMaintenanceSettings maintenance) throws IOException {
        this.telemetry=telemetry;
        if(!deployment.role().equals("all") && !database.startsWith("jdbc:mysql:") && !database.startsWith("jdbc:h2:tcp:"))
            throw new IllegalArgumentException("Separate roles require a shared MySQL database (H2 TCP is for integration tests)");
        if(deployment.enabled("runtime")) {
            runtime=new SessionRuntime(store,log,blobs,settings,telemetry,security,maintenance);
            if(!Set.of("127.0.0.1","localhost","::1").contains(grpc.bindHost()) && grpc.serviceKey().isEmpty())
                throw new IllegalArgumentException("Non-loopback gRPC binding requires agent.grpc.service-key");
            var builder=NettyServerBuilder.forAddress(new java.net.InetSocketAddress(grpc.bindHost(),port))
                .keepAliveTime(settings.grpcKeepaliveMs(),TimeUnit.MILLISECONDS)
                .keepAliveTimeout(settings.grpcKeepaliveTimeoutMs(),TimeUnit.MILLISECONDS)
                .permitKeepAliveTime(settings.grpcKeepaliveMs(),TimeUnit.MILLISECONDS).permitKeepAliveWithoutCalls(false)
                .maxInboundMessageSize(66560)
                .intercept(InternalRpcAuth.server(grpc.serviceKey()))
                .addService(runtime);
            if(grpc.tlsEnabled())builder.sslContext(GrpcSslContexts.forServer(new File(grpc.certificate()),new File(grpc.privateKey()))
                .trustManager(new File(grpc.trustCertificate())).clientAuth(ClientAuth.REQUIRE).build());
            server=builder.build().start();
        }else {server=null;runtime=null;}
        if(deployment.enabled("gateway")) {
            String target=grpc.target();
            if(target.isBlank()) {
                if(server==null)throw new IllegalArgumentException("Gateway role requires agent.grpc.target");
                target="127.0.0.1:"+server.getPort();
            }
            var builder=NettyChannelBuilder.forTarget(target).defaultLoadBalancingPolicy("round_robin")
                .keepAliveTime(settings.grpcKeepaliveMs(),TimeUnit.MILLISECONDS)
                .keepAliveTimeout(settings.grpcKeepaliveTimeoutMs(),TimeUnit.MILLISECONDS).keepAliveWithoutCalls(false)
                .maxInboundMessageSize(settings.queueBytes()).intercept(InternalRpcAuth.client(grpc.serviceKey()));
            if(grpc.tlsEnabled())builder.sslContext(GrpcSslContexts.forClient().trustManager(new File(grpc.trustCertificate()))
                .keyManager(new File(grpc.certificate()),new File(grpc.privateKey())).build());
            else builder.usePlaintext();
            channel=builder.build();
        }else channel=null;
    }
    ExecutionTelemetry telemetry(){return telemetry;}
    ManagedChannel channel(){if(channel==null)throw new IllegalStateException("Gateway is disabled");return channel;}
    public Health health() {
        if(server!=null && server.isShutdown())return Health.down().build();
        if(channel!=null && channel.getState(true)!=ConnectivityState.READY)return Health.down().build();
        return Health.up().build();
    }
    @PreDestroy void close() throws InterruptedException {
        if(channel!=null)channel.shutdownNow();if(server!=null)server.shutdownNow();
        if(runtime!=null)runtime.close();
        if(channel!=null)channel.awaitTermination(3,TimeUnit.SECONDS);if(server!=null)server.awaitTermination(3,TimeUnit.SECONDS);
    }
}
