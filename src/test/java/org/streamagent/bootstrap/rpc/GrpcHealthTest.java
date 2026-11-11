package org.streamagent.bootstrap.rpc;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.grpc.ConnectivityState;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckRequest;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.health.v1.HealthGrpc;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.stub.StreamObserver;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.bootstrap.deployment.GrpcSettings;
import org.streamagent.bootstrap.deployment.InternalRpcAuth;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.SessionServiceGrpc;
import org.streamagent.runtime.RuntimeMaintenanceSettings;

import java.net.InetSocketAddress;
import java.util.concurrent.TimeUnit;

class GrpcHealthTest {
    private static final String KEY = "test-health-key";

    private GrpcTransport gateway(Server server, String key) throws Exception {
        return new GrpcTransport(
                0,
                mock(DurableStore.class),
                mock(OutputLog.class),
                mock(AudioStorage.class),
                GrpcStartupCleanupTest.transport(),
                mock(ExecutionTelemetry.class),
                new DeploymentSettings("gateway"),
                new GrpcSettings(
                        "127.0.0.1", "127.0.0.1:" + server.getPort(), key, false, "", "", ""),
                mock(SessionSecurity.class),
                "jdbc:h2:tcp:health-test",
                new RuntimeMaintenanceSettings());
    }

    private Server server(io.grpc.BindableService service) throws Exception {
        return NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .intercept(InternalRpcAuth.server(KEY))
                .addService(service)
                .build()
                .start();
    }

    private static HealthStatusManager serving() {
        var manager = new HealthStatusManager();
        manager.setStatus(
                SessionServiceGrpc.SERVICE_NAME, HealthCheckResponse.ServingStatus.SERVING);
        return manager;
    }

    private static void stop(Server server) throws InterruptedException {
        server.shutdownNow().awaitTermination(3, TimeUnit.SECONDS);
    }

    @Test
    void coldAndIdleConnectionsProbeTheActualAuthenticatedService() throws Exception {
        var manager = serving();
        var server = server(manager.getHealthService());
        var gateway = gateway(server, KEY);
        try {
            assertEquals(ConnectivityState.IDLE, gateway.channel().getState(false));
            assertEquals(Status.UP, gateway.health().getStatus());
            gateway.channel().enterIdle();
            assertEquals(ConnectivityState.IDLE, gateway.channel().getState(false));
            assertEquals(Status.UP, gateway.health().getStatus());
            manager.setStatus(
                    SessionServiceGrpc.SERVICE_NAME, HealthCheckResponse.ServingStatus.NOT_SERVING);
            assertEquals(Status.DOWN, gateway.health().getStatus());
            manager.setStatus(
                    SessionServiceGrpc.SERVICE_NAME, HealthCheckResponse.ServingStatus.SERVING);
            assertEquals(Status.UP, gateway.health().getStatus());
            stop(server);
            assertEquals(Status.DOWN, gateway.health().getStatus());
        } finally {
            gateway.close();
            stop(server);
        }
    }

    @Test
    void readyChannelWithWrongOrMissingCredentialsIsNotHealthy() throws Exception {
        var server = server(serving().getHealthService());
        try {
            for (String key : new String[] {"wrong-key", ""}) {
                var gateway = gateway(server, key);
                try {
                    assertEquals(Status.DOWN, gateway.health().getStatus());
                    assertEquals(ConnectivityState.READY, gateway.channel().getState(false));
                    assertEquals(Status.DOWN, gateway.health().getStatus());
                } finally {
                    gateway.close();
                }
            }
        } finally {
            stop(server);
        }
    }

    @Test
    void missingNamedServiceOrOldRuntimeWithoutHealthFailsClosed() throws Exception {
        for (var service :
                new io.grpc.BindableService[] {
                    new HealthStatusManager().getHealthService(),
                    new SessionServiceGrpc.SessionServiceImplBase() {}
                }) {
            var server = server(service);
            var gateway = gateway(server, KEY);
            try {
                assertEquals(Status.DOWN, gateway.health().getStatus());
            } finally {
                gateway.close();
                stop(server);
            }
        }
    }

    @Test
    void unresponsiveHealthCallHasABoundedDeadline() throws Exception {
        var server =
                server(
                        new HealthGrpc.HealthImplBase() {
                            @Override
                            public void check(
                                    HealthCheckRequest request,
                                    StreamObserver<HealthCheckResponse> response) {
                                // Keep the request open: an HTTP/2 connection alone must not
                                // satisfy readiness.
                            }
                        });
        var gateway = gateway(server, KEY);
        try {
            long start = System.nanoTime();
            assertEquals(Status.DOWN, gateway.health().getStatus());
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsed < 2000, "Health probe exceeded its deadline tolerance: " + elapsed);
        } finally {
            gateway.close();
            stop(server);
        }
    }

    @Test
    void productionRuntimePublishesItsNamedServiceAndProtectsTheProbe() throws Exception {
        var log = mock(OutputLog.class);
        when(log.subscribe(any())).thenReturn(mock(AutoCloseable.class));
        var transport =
                GrpcStartupCleanupTest.start(
                        0, log, new GrpcSettings("127.0.0.1", "", KEY, false, "", "", ""));
        try {
            assertEquals(Status.UP, transport.health().getStatus());
            var response =
                    HealthGrpc.newBlockingStub(transport.channel())
                            .withDeadlineAfter(1, TimeUnit.SECONDS)
                            .check(
                                    HealthCheckRequest.newBuilder()
                                            .setService(SessionServiceGrpc.SERVICE_NAME)
                                            .build());
            assertEquals(HealthCheckResponse.ServingStatus.SERVING, response.getStatus());
        } finally {
            transport.close();
        }
        assertEquals(Status.DOWN, transport.health().getStatus());
    }

    @Test
    void workerHasNoRpcDependency() throws Exception {
        var transport =
                new GrpcTransport(
                        0,
                        mock(DurableStore.class),
                        mock(OutputLog.class),
                        mock(AudioStorage.class),
                        GrpcStartupCleanupTest.transport(),
                        mock(ExecutionTelemetry.class),
                        new DeploymentSettings("worker"),
                        new GrpcSettings("127.0.0.1", "", "", false, "", "", ""),
                        mock(SessionSecurity.class),
                        "jdbc:h2:tcp:health-worker",
                        new RuntimeMaintenanceSettings());
        try {
            assertEquals(Status.UP, transport.health().getStatus());
        } finally {
            transport.close();
        }
    }
}
