package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.model.Models;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.http.SessionController;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.output.RedisOutputNotifications;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.ServerEvent;
import org.streamagent.runtime.SessionRuntime;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.tools.AgentTools;

import java.util.Map;

class RedisDeliveryAdmissionTest {
    @SuppressWarnings("unchecked")
    @Test
    void unavailableDeliveryRejectsNewSessionsRpcAndWorkerClaimsBeforeDatabaseAccess() {
        var notifications = mock(RedisOutputNotifications.class);
        when(notifications.available()).thenReturn(false);
        var store = mock(DurableStore.class);
        var tasks = mock(DatabaseTasks.class);
        var controller = new SessionController(store, tasks);
        ReflectionTestUtils.setField(controller, "notifications", notifications);
        assertThrows(
                RedisOutputNotifications.Unavailable.class,
                () -> controller.create(Map.of("client_stream_id", "browser"), null).block());
        var log = mock(OutputLog.class);
        doThrow(new RedisOutputNotifications.Unavailable()).when(log).requireDelivery();
        var telemetry = mock(ExecutionTelemetry.class);
        try (var runtime =
                new SessionRuntime(
                        store,
                        log,
                        mock(AudioStorage.class),
                        new TransportSettings(
                                16, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000, 2000,
                                30000, 10000),
                        telemetry)) {
            ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
            runtime.connect(response);
            var failure = org.mockito.ArgumentCaptor.forClass(Throwable.class);
            verify(response).onError(failure.capture());
            assertEquals(
                    Status.Code.UNAVAILABLE, Status.fromThrowable(failure.getValue()).getCode());
            verify(response, never()).request(anyInt());
        }
        var worker =
                spy(
                        new RunWorker(
                                store,
                                mock(Models.class),
                                mock(AudioStorage.class),
                                10000,
                                telemetry,
                                "admission-fixture",
                                0,
                                1,
                                mock(ContextService.class),
                                mock(AgentTools.class),
                                mock(ModelBudget.class)));
        // Startup recovery is independent maintenance and intentionally runs during a delivery
        // outage.
        // Isolate claim admission rather than racing that background task on the same store mock.
        doNothing().when(worker).recover();
        ReflectionTestUtils.setField(worker, "notifications", notifications);
        try {
            worker.start();
            worker.poll();
            verifyNoInteractions(store, tasks);
        } finally {
            worker.close();
        }
    }
}
