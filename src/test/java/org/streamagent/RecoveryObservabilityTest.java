package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.execution.RunWorker;

class RecoveryObservabilityTest {
    private RunWorker worker(DurableStore store, ExecutionTelemetry telemetry) {
        var worker =
                new RunWorker(
                        store,
                        mock(org.streamagent.domain.model.Models.class),
                        mock(org.streamagent.infrastructure.output.AudioStorage.class),
                        10000,
                        telemetry,
                        "worker",
                        0,
                        1,
                        mock(org.streamagent.domain.context.ContextService.class),
                        mock(org.streamagent.worker.tools.AgentTools.class),
                        mock(org.streamagent.worker.model.ModelBudget.class));
        ReflectionTestUtils.setField(worker, "started", true);
        return worker;
    }

    @Test
    void successfulScanRecordsProcessedCountOnSpanOnly() {
        var store = mock(DurableStore.class);
        var telemetry = mock(ExecutionTelemetry.class);
        var scope = mock(ExecutionTelemetry.Scope.class);
        when(telemetry.open("worker.recovery.scan", "", java.util.Map.of())).thenReturn(scope);
        when(store.recoverExpired(32, 250, 2)).thenReturn(2);
        var worker = worker(store, telemetry);
        try {
            worker.recover();
            verify(scope).tag("recovery.processed", "2");
            verify(scope).close();
            verify(scope, never()).error(anyString(), any(Throwable.class));
        } finally {
            worker.close();
        }
    }

    @Test
    void failedScanIsNotReportedAsSuccessAndAdmissionIsReleased() {
        var store = mock(DurableStore.class);
        var telemetry = mock(ExecutionTelemetry.class);
        var scope = mock(ExecutionTelemetry.Scope.class);
        when(telemetry.open("worker.recovery.scan", "", java.util.Map.of())).thenReturn(scope);
        var failure = new IllegalStateException("database unavailable");
        when(store.recoverExpired(32, 250, 2)).thenThrow(failure).thenReturn(0);
        var worker = worker(store, telemetry);
        try {
            assertSame(failure, assertThrows(IllegalStateException.class, worker::recover));
            verify(scope).error("recovery_failed", failure);
            verify(scope).close();
            assertFalse(
                    ((java.util.concurrent.atomic.AtomicBoolean)
                                    ReflectionTestUtils.getField(worker, "recovering"))
                            .get());
            worker.recover();
            verify(store, times(2)).recoverExpired(32, 250, 2);
        } finally {
            worker.close();
        }
    }
}
