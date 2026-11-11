package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.grpc.stub.ServerCallStreamObserver;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.rpc.IdentityFailure;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;
import org.streamagent.runtime.SessionRuntime;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

class RuntimeSchedulingTest {
    @SuppressWarnings("unchecked")
    @Test
    void simultaneousStaleClosuresBoundIdentityQueriesAndReleaseSlotsOnFailure() throws Exception {
        var store = mock(DurableStore.class);
        var security = mock(org.streamagent.domain.security.SessionSecurity.class);
        when(security.enabled()).thenReturn(true);
        var caller =
                new org.streamagent.domain.security.SessionSecurity.Identity(
                        "tenant",
                        "user",
                        java.util.Set.of("runs:read"),
                        java.util.Map.of(),
                        Long.MAX_VALUE);
        var entered = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        doAnswer(
                        call -> {
                            entered.countDown();
                            assertTrue(release.await(5, TimeUnit.SECONDS));
                            throw org.streamagent.domain.security.SessionSecurity.denied();
                        })
                .when(security)
                .requireCaller(anyString(), same(caller), eq("runs:read"), eq(false));
        try (var runtime =
                        new SessionRuntime(
                                store,
                                mock(OutputLog.class),
                                mock(AudioStorage.class),
                                new TransportSettings(
                                        32, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000,
                                        2000, 30000, 10000),
                                mock(ExecutionTelemetry.class),
                                security);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            ((ScheduledThreadPoolExecutor)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                    runtime, "timer"))
                    .shutdownNow();
            var connections =
                    (java.util.Set<Object>)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                    runtime, "attached");
            var checks =
                    (Semaphore)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                    runtime, "identityChecks");
            var outputs = new java.util.ArrayList<ServerCallStreamObserver<ServerEvent>>();
            var work = new java.util.ArrayList<Future<?>>();
            try {
                for (int i = 0; i < 9; i++) {
                    ServerCallStreamObserver<ServerEvent> output =
                            mock(ServerCallStreamObserver.class);
                    var previous = java.util.Set.copyOf(connections);
                    runtime.connect(output);
                    var connection =
                            connections.stream()
                                    .filter(c -> !previous.contains(c))
                                    .findFirst()
                                    .orElseThrow();
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            connection,
                            "binding",
                            new DurableStore.Binding("closed-" + i, 1, 1, 0, 0));
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            connection, "caller", caller);
                    outputs.add(output);
                    work.add(
                            threads.submit(
                                    () ->
                                            org.springframework.test.util.ReflectionTestUtils
                                                    .invokeMethod(
                                                            connection,
                                                            "terminateStale",
                                                            "fixture stale connection")));
                    if (i == 3) assertTrue(entered.await(5, TimeUnit.SECONDS));
                    if (i >= 4) work.getLast().get(3, TimeUnit.SECONDS);
                }
                assertEquals(0, checks.availablePermits());
                verify(security, times(4))
                        .requireCaller(anyString(), same(caller), eq("runs:read"), eq(false));
            } finally {
                release.countDown();
            }
            for (var future : work) future.get(5, TimeUnit.SECONDS);
            assertEquals(4, checks.availablePermits());
            for (int i = 0; i < outputs.size(); i++) {
                var failure = org.mockito.ArgumentCaptor.forClass(Throwable.class);
                verify(outputs.get(i)).onError(failure.capture());
                assertEquals(i < 4, IdentityFailure.matches(failure.getValue()));
            }
            doThrow(new IllegalStateException("fixture storage failure"))
                    .when(security)
                    .requireCaller(anyString(), same(caller), eq("runs:read"), eq(false));
            ServerCallStreamObserver<ServerEvent> output = mock(ServerCallStreamObserver.class);
            var previous = java.util.Set.copyOf(connections);
            runtime.connect(output);
            var connection =
                    connections.stream()
                            .filter(c -> !previous.contains(c))
                            .findFirst()
                            .orElseThrow();
            org.springframework.test.util.ReflectionTestUtils.setField(
                    connection, "binding", new DurableStore.Binding("storage-failure", 1, 1, 0, 0));
            org.springframework.test.util.ReflectionTestUtils.setField(
                    connection, "caller", caller);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    connection,
                    "safe",
                    (Runnable)
                            () ->
                                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                                            connection,
                                            "terminateStale",
                                            "fixture stale connection"));
            var failure = org.mockito.ArgumentCaptor.forClass(Throwable.class);
            verify(output).onError(failure.capture());
            assertFalse(IdentityFailure.matches(failure.getValue()));
            assertEquals(4, checks.availablePermits());
        }
    }

    @Test
    void streamInitializationAndCompletionFailuresReturnExactlyOneSlot() throws Exception {
        for (String stage :
                java.util.List.of(
                        "configure", "handler", "cancel-then-fail", "request", "complete")) {
            var settings =
                    new TransportSettings(
                            1, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000, 2000, 30000,
                            10000);
            var store = mock(DurableStore.class);
            try (var runtime =
                    new SessionRuntime(
                            store,
                            mock(OutputLog.class),
                            mock(AudioStorage.class),
                            settings,
                            mock(ExecutionTelemetry.class))) {
                ServerCallStreamObserver<ServerEvent> failed = mock(ServerCallStreamObserver.class);
                var original = new IllegalStateException("fixture stream failure");
                switch (stage) {
                    case "configure" -> doThrow(original).when(failed).disableAutoRequest();
                    case "handler" -> doThrow(original).when(failed).setOnCancelHandler(any());
                    case "cancel-then-fail" ->
                            doAnswer(
                                            call -> {
                                                call.getArgument(0, Runnable.class).run();
                                                throw original;
                                            })
                                    .when(failed)
                                    .setOnCancelHandler(any());
                    case "request" -> doThrow(original).when(failed).request(1);
                    case "complete" -> doThrow(original).when(failed).onCompleted();
                }
                if (stage.equals("complete")) {
                    var input = runtime.connect(failed);
                    assertSame(
                            original,
                            assertThrows(IllegalStateException.class, input::onCompleted));
                } else
                    assertSame(
                            original,
                            assertThrows(
                                    IllegalStateException.class, () -> runtime.connect(failed)));
                var slots =
                        (Semaphore)
                                org.springframework.test.util.ReflectionTestUtils.getField(
                                        runtime, "connections");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (slots.availablePermits() == 0 && System.nanoTime() < deadline)
                    Thread.sleep(5);
                assertEquals(1, slots.availablePermits(), stage);
                ServerCallStreamObserver<ServerEvent> accepted =
                        mock(ServerCallStreamObserver.class);
                var replacement = runtime.connect(accepted);
                verify(accepted).request(1);
                verify(accepted, never()).onError(any());
                replacement.onError(original);
                replacement.onError(original);
                replacement.onCompleted();
                deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (slots.availablePermits() == 0 && System.nanoTime() < deadline)
                    Thread.sleep(5);
                assertEquals(
                        1, slots.availablePermits(), "duplicate close must not inflate capacity");
                verifyNoInteractions(store);
            }
        }
    }

    @Test
    void cancelledConnectionKeepsItsSlotUntilInflightAttachFinishes() throws Exception {
        var settings =
                new TransportSettings(
                        1, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000, 2000, 30000,
                        10000);
        var store = mock(DurableStore.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var detached = new CountDownLatch(1);
        var binding = new DurableStore.Binding("blocked-attach", 1, 1, 0, 0);
        when(store.attach(anyString(), anyString(), anyString(), anyLong()))
                .thenAnswer(
                        call -> {
                            entered.countDown();
                            assertTrue(release.await(3, TimeUnit.SECONDS));
                            return binding;
                        });
        doAnswer(
                        call -> {
                            detached.countDown();
                            return null;
                        })
                .when(store)
                .detach(binding);
        var runtime =
                new SessionRuntime(
                        store,
                        mock(OutputLog.class),
                        mock(AudioStorage.class),
                        settings,
                        mock(ExecutionTelemetry.class));
        try (runtime) {
            ServerCallStreamObserver<ServerEvent> first = mock(ServerCallStreamObserver.class);
            when(first.isReady()).thenReturn(true);
            var input = runtime.connect(first);
            input.onNext(
                    ClientEvent.newBuilder()
                            .setResume(
                                    ResumeRequest.newBuilder()
                                            .setSessionId("blocked-attach")
                                            .setResumeToken("fixture")
                                            .setClientStreamId("fixture"))
                            .build());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            input.onError(new IllegalStateException("client disconnected"));
            ServerCallStreamObserver<ServerEvent> rejected = mock(ServerCallStreamObserver.class);
            runtime.connect(rejected);
            verify(rejected).onError(any());
            verify(rejected, never()).request(anyInt());
            release.countDown();
            assertTrue(detached.await(3, TimeUnit.SECONDS));
            var slots =
                    (Semaphore)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                    runtime, "connections");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (slots.availablePermits() == 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(1, slots.availablePermits());
            ServerCallStreamObserver<ServerEvent> accepted = mock(ServerCallStreamObserver.class);
            var replacement = runtime.connect(accepted);
            verify(accepted).request(1);
            verify(accepted, never()).onError(any());
            replacement.onError(new IllegalStateException("fixture cleanup"));
        } finally {
            release.countDown();
        }
    }

    static java.util.stream.Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void activeRunHintIsScopedToSessionAndTracksDurableTerminalStates(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var other = DurableStoreTest.bind(f.store);
            assertFalse(f.store.hasActiveRun(binding.sessionId()));
            String first = f.store.accept(binding, DurableStoreTest.command(1, "first")).runId();
            assertTrue(f.store.hasActiveRun(binding.sessionId()));
            assertFalse(f.store.hasActiveRun(other.sessionId()));
            var run = f.store.claim(first, "worker", 10000);
            assertTrue(f.store.hasActiveRun(binding.sessionId()));
            f.store.complete(run, "done");
            assertFalse(f.store.hasActiveRun(binding.sessionId()));
            String second = f.store.accept(binding, DurableStoreTest.command(2, "second")).runId();
            f.store.fail(f.store.claim(second, "worker", 10000), "failed");
            assertFalse(f.store.hasActiveRun(binding.sessionId()));
            f.store.accept(binding, DurableStoreTest.command(3, "third"));
            assertTrue(f.store.hasActiveRun(binding.sessionId()));
            f.store.revoke(binding.sessionId());
            assertFalse(f.store.hasActiveRun(binding.sessionId()));
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void hundredsOfConnectionsUseVirtualWorkersAndTwoSharedTimerThreadsAndReleaseOnClose()
            throws Exception {
        var baseline =
                Thread.getAllStackTraces().keySet().stream()
                        .map(Thread::threadId)
                        .collect(Collectors.toSet());
        var settings =
                new TransportSettings(
                        512, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000, 2000, 30000,
                        10000);
        int connections = 300;
        var handled = new CountDownLatch(connections);
        var allVirtual = new AtomicBoolean(true);
        var store = mock(DurableStore.class);
        var runtime =
                new SessionRuntime(
                        store,
                        mock(OutputLog.class),
                        mock(AudioStorage.class),
                        settings,
                        mock(ExecutionTelemetry.class));
        try (runtime) {
            for (int i = 0; i < connections; i++) {
                ServerCallStreamObserver<ServerEvent> response =
                        mock(ServerCallStreamObserver.class);
                when(response.isReady()).thenReturn(true);
                doAnswer(
                                call -> {
                                    if (!Thread.currentThread().isVirtual()) allVirtual.set(false);
                                    ServerEvent event = call.getArgument(0);
                                    assertEquals("command.nack", event.getType());
                                    handled.countDown();
                                    return null;
                                })
                        .when(response)
                        .onNext(any());
                var input = runtime.connect(response);
                input.onNext(ClientEvent.newBuilder().setHeartbeat("requires-resume").build());
            }
            assertTrue(handled.await(10, TimeUnit.SECONDS));
            assertTrue(allVirtual.get());
            var created =
                    Thread.getAllStackTraces().keySet().stream()
                            .filter(t -> !baseline.contains(t.threadId()))
                            .toList();
            assertTrue(
                    created.stream().noneMatch(t -> t.getName().startsWith("runtime-connection-")));
            assertTrue(
                    created.stream().filter(t -> t.getName().startsWith("runtime-timer-")).count()
                            <= 2);
            verifyNoInteractions(store);
        }
        ServerCallStreamObserver<ServerEvent> rejected = mock(ServerCallStreamObserver.class);
        runtime.connect(rejected);
        verify(rejected).onError(any());
        verify(rejected, never()).request(anyInt());
    }
}
