package org.streamagent.bootstrap.rpc;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.streamagent.bootstrap.deployment.*;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.runtime.RuntimeMaintenanceSettings;

import java.net.*;

class GrpcStartupCleanupTest {
    static TransportSettings transport() {
        return new TransportSettings(
                16, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000, 2000, 30000, 10000);
    }

    static GrpcTransport start(int port, OutputLog log, GrpcSettings rpc) throws Exception {
        return new GrpcTransport(
                port,
                mock(DurableStore.class),
                log,
                mock(AudioStorage.class),
                transport(),
                mock(ExecutionTelemetry.class),
                new DeploymentSettings("all"),
                rpc,
                mock(SessionSecurity.class),
                "jdbc:h2:mem:startup-cleanup",
                new RuntimeMaintenanceSettings());
    }

    @Test
    void occupiedPortClosesRuntimeSubscriptionCreatedBeforeServerStart() throws Exception {
        try (var occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var log = mock(OutputLog.class);
            var subscription = mock(AutoCloseable.class);
            when(log.subscribe(any())).thenReturn(subscription);
            assertThrows(
                    java.io.IOException.class,
                    () ->
                            start(
                                    occupied.getLocalPort(),
                                    log,
                                    new GrpcSettings("127.0.0.1", "", "", false, "", "", "")));
            verify(subscription).close();
        }
    }

    @Test
    void invalidTlsFilesFailBeforeCreatingRuntimeOrSubscriptions() {
        var log = mock(OutputLog.class);
        assertThrows(
                Exception.class,
                () ->
                        start(
                                0,
                                log,
                                new GrpcSettings(
                                        "127.0.0.1",
                                        "",
                                        "",
                                        true,
                                        "/missing/stream-agent-test/server.crt",
                                        "/missing/stream-agent-test/server.key",
                                        "/missing/stream-agent-test/ca.crt")));
        verifyNoInteractions(log);
    }

    @Test
    void invalidRemoteBindingIsRejectedBeforeCreatingRuntime() {
        var log = mock(OutputLog.class);
        assertThrows(
                IllegalArgumentException.class,
                () -> start(0, log, new GrpcSettings("0.0.0.0", "", "", false, "", "", "")));
        verifyNoInteractions(log);
    }
}
