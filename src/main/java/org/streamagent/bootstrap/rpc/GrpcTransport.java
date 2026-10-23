package org.streamagent.bootstrap.rpc;

import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.bootstrap.deployment.GrpcSettings;
import org.streamagent.bootstrap.deployment.InternalRpcAuth;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.runtime.RuntimeMaintenanceSettings;
import org.streamagent.runtime.SessionRuntime;

import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.*;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.boot.actuate.health.*;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import java.io.*;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Component("grpc")
public class GrpcTransport implements HealthIndicator, org.streamagent.infrastructure.rpc.GatewayRpcConnection {
    private final Server server;
    private final ManagedChannel channel;
    private final SessionRuntime runtime;
    private final ExecutionTelemetry telemetry;
    public GrpcTransport(@Value("${agent.grpc.port:9090}")int port,org.streamagent.infrastructure.persistence.DurableStore store,
        org.streamagent.infrastructure.output.OutputLog log,org.streamagent.infrastructure.output.AudioStorage blobs,TransportSettings settings,
        ExecutionTelemetry telemetry,DeploymentSettings deployment,GrpcSettings grpc,org.streamagent.domain.security.SessionSecurity security,
        @Value("${spring.datasource.url}")String database,RuntimeMaintenanceSettings maintenance) throws IOException {
        this.telemetry=telemetry;
        if(!deployment.role().equals("all") && !database.startsWith("jdbc:mysql:") && !database.startsWith("jdbc:h2:tcp:"))
            throw new IllegalArgumentException("Separate roles require a shared MySQL database (H2 TCP is for integration tests)");
        if(deployment.enabled("runtime") && !Set.of("127.0.0.1","localhost","::1").contains(grpc.bindHost()) && grpc.serviceKey().isEmpty())
            throw new IllegalArgumentException("Non-loopback gRPC binding requires agent.grpc.service-key");
        if(deployment.enabled("gateway") && !deployment.enabled("runtime") && grpc.target().isBlank())
            throw new IllegalArgumentException("Gateway role requires agent.grpc.target");
        var serverTls=grpc.tlsEnabled() && deployment.enabled("runtime")?GrpcSslContexts.forServer(new File(grpc.certificate()),new File(grpc.privateKey()))
            .trustManager(new File(grpc.trustCertificate())).clientAuth(ClientAuth.REQUIRE).build():null;
        var clientTls=grpc.tlsEnabled() && deployment.enabled("gateway")?GrpcSslContexts.forClient().trustManager(new File(grpc.trustCertificate()))
            .keyManager(new File(grpc.certificate()),new File(grpc.privateKey())).build():null;
        Server openedServer=null;ManagedChannel openedChannel=null;SessionRuntime openedRuntime=null;
        try {
            if(deployment.enabled("runtime")) {
                openedRuntime=new SessionRuntime(store,log,blobs,settings,telemetry,security,maintenance);
                var builder=NettyServerBuilder.forAddress(new java.net.InetSocketAddress(grpc.bindHost(),port))
                    .keepAliveTime(settings.grpcKeepaliveMs(),TimeUnit.MILLISECONDS)
                    .keepAliveTimeout(settings.grpcKeepaliveTimeoutMs(),TimeUnit.MILLISECONDS)
                    .permitKeepAliveTime(settings.grpcKeepaliveMs(),TimeUnit.MILLISECONDS).permitKeepAliveWithoutCalls(false)
                    .maxInboundMessageSize(66560)
                    .intercept(InternalRpcAuth.server(grpc.serviceKey()))
                    .addService(openedRuntime);
                if(serverTls!=null)builder.sslContext(serverTls);
                openedServer=builder.build();
                openedServer.start();
            }
            if(deployment.enabled("gateway")) {
                String target=grpc.target();
                if(target.isBlank()) {
                    if(openedServer==null)throw new IllegalArgumentException("Gateway role requires agent.grpc.target");
                    target="127.0.0.1:"+openedServer.getPort();
                }
                var builder=NettyChannelBuilder.forTarget(target).defaultLoadBalancingPolicy("round_robin")
                    .keepAliveTime(settings.grpcKeepaliveMs(),TimeUnit.MILLISECONDS)
                    .keepAliveTimeout(settings.grpcKeepaliveTimeoutMs(),TimeUnit.MILLISECONDS).keepAliveWithoutCalls(false)
                    .maxInboundMessageSize(settings.queueBytes()).intercept(InternalRpcAuth.client(grpc.serviceKey()));
                if(clientTls!=null)builder.sslContext(clientTls);
                else builder.usePlaintext();
                openedChannel=builder.build();
            }
        }catch(IOException|RuntimeException|Error failure) {
            cleanup(openedChannel,openedServer,openedRuntime,failure);
            throw failure;
        }
        server=openedServer;channel=openedChannel;runtime=openedRuntime;
    }
    private static void cleanup(ManagedChannel channel,Server server,SessionRuntime runtime,Throwable failure) {
        if(channel!=null)try{channel.shutdownNow();}catch(RuntimeException cleanupFailure){failure.addSuppressed(cleanupFailure);}
        if(server!=null)try{server.shutdownNow();}catch(RuntimeException cleanupFailure){failure.addSuppressed(cleanupFailure);}
        if(runtime!=null)try{runtime.close();}catch(RuntimeException cleanupFailure){failure.addSuppressed(cleanupFailure);}
    }
    public ExecutionTelemetry telemetry(){return telemetry;}
    public ManagedChannel channel(){if(channel==null)throw new IllegalStateException("Gateway is disabled");return channel;}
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
