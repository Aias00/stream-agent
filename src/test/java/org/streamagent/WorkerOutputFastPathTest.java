package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.AgentRuntime;
import org.streamagent.domain.model.*;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class WorkerOutputFastPathTest {
    @ParameterizedTest
    @ValueSource(
            strings = {
                "UPDATE agent_api_client SET enabled=FALSE WHERE client_id='alpha'",
                "UPDATE agent_api_task SET deadline=0",
                "UPDATE agent_api_task SET client_id='other'",
                "UPDATE agent_api_task SET protocol_version=2"
            })
    void serviceIdentityChecksTheAgentOnceAndStillRejectsChangedAuthority(String invalidation)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            f.client("other");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var task = f.tasks.submit(caller, "fast-path", f.request());
            String session =
                    f.base.db.queryForObject(
                            "SELECT session_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id"));
            var security = (SessionSecurity) ReflectionTestUtils.getField(f.base.store, "security");
            var access = spy(f.access);
            var beans = new StaticListableBeanFactory();
            beans.addBean("access", access);
            ReflectionTestUtils.setField(
                    security, "apiClients", beans.getBeanProvider(ApiAccess.class));
            security.identity(session);
            verify(access, times(1)).requireServiceSession(eq(session), any(), eq("generate"));
            verify(access, times(1)).requireServiceAgent(any(), eq("generate"));
            f.base.db.update(invalidation);
            assertThrows(DurableStore.ProtocolException.class, () -> security.identity(session));
        }
    }

    @Test
    void textUsesOneTransactionalFenceWithoutPreflightReads() throws Exception {
        output(null);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "lease_until=0",
                "execution_epoch=execution_epoch+1",
                "owner_id='other'",
                "status='CANCELLED'"
            })
    void authorityChangedImmediatelyBeforePersistenceStillRejectsText(String invalidation)
            throws Exception {
        output(invalidation);
    }

    private void output(String invalidation) throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var store = spy(f.store);
            var activeChecks = new AtomicInteger();
            var outerChecks = new AtomicInteger();
            var insideFence = ThreadLocal.withInitial(() -> false);
            var preflightChecks = new AtomicInteger(-1);
            var fencedChecks = new AtomicInteger();
            doAnswer(
                            call -> {
                                boolean previous = insideFence.get();
                                insideFence.set(true);
                                try {
                                    return call.callRealMethod();
                                } finally {
                                    insideFence.set(previous);
                                }
                            })
                    .when(store)
                    .fenced(any(), any());
            doAnswer(
                            call -> {
                                activeChecks.incrementAndGet();
                                if (!insideFence.get()) outerChecks.incrementAndGet();
                                return call.callRealMethod();
                            })
                    .when(store)
                    .active(any());
            doAnswer(
                            call -> {
                                int before = activeChecks.get();
                                try {
                                    return call.callRealMethod();
                                } finally {
                                    fencedChecks.addAndGet(activeChecks.get() - before);
                                }
                            })
                    .when(store)
                    .output(any(), any());
            var models = mock(Models.class);
            when(models.synthesize(anyString())).thenReturn(Flux.empty());
            var context = mock(ContextService.class);
            when(context.prepare(any(), anyString(), anyString()))
                    .thenReturn(List.of(new Models.Message("user", "fixture")));
            AgentRuntime runtime =
                    new AgentRuntime() {
                        public Descriptor descriptor() {
                            return NATIVE_DESCRIPTOR;
                        }

                        public Conversation open(
                                org.streamagent.domain.execution.ExecutionContext execution,
                                List<Models.Message> messages) {
                            return new Conversation() {
                                public Flux<Models.ChatChunk> next() {
                                    return Flux.just(new Models.ChatChunk("answer", List.of()))
                                            .doOnNext(
                                                    chunk -> {
                                                        activeChecks.set(0);
                                                        outerChecks.set(0);
                                                    });
                                }

                                public boolean continueWith(
                                        String text, List<Models.ToolCall> calls) {
                                    return false;
                                }

                                public FinalTextMode finalTextMode() {
                                    return FinalTextMode.ALL_TURNS;
                                }
                            };
                        }
                    };
            AudioStorage audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent event) {
                            preflightChecks.set(outerChecks.get());
                            // Invalidate after every optional preflight check, before the mandatory
                            // fence.
                            if (invalidation != null)
                                f.db.update(
                                        "UPDATE agent_run SET "
                                                + invalidation
                                                + " WHERE status='RUNNING'");
                            return event;
                        }

                        public ServerEvent hydrate(ServerEvent event) {
                            return event;
                        }
                    };
            var worker =
                    new RunWorker(
                            store,
                            models,
                            audio,
                            10000,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            "fast-path",
                            0,
                            1,
                            context,
                            runtime,
                            new ModelBudget(f.db, store, new ModelSettings()));
            try {
                var binding = DurableStoreTest.bind(store);
                String id = store.accept(binding, DurableStoreTest.command(1, "fixture")).runId();
                worker.start();
                worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(5))
                        .untilAsserted(
                                () -> {
                                    assertTrue(preflightChecks.get() >= 0);
                                    verify(store, times(1)).output(any(), any());
                                    assertEquals(1, fencedChecks.get());
                                    if (invalidation == null)
                                        assertEquals("COMPLETED", store.run(id).status());
                                });
                assertEquals(
                        0,
                        preflightChecks.get(),
                        "Text must rely on the transactional fence instead of duplicate preflight"
                                + " reads");
                assertEquals(
                        invalidation == null ? 1 : 0,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_event WHERE run_id=? AND output_seq>0",
                                Integer.class,
                                id));
            } finally {
                worker.close();
            }
        } finally {
            meters.close();
        }
    }
}
