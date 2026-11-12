package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.AgentAcl;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.OutboxMaintenance;

import java.io.IOException;

class OutboxPolicyTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void appendPreservesReliableEventsAndBusinessSequencesWithOrWithoutOutbox(boolean enabled) {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            ReflectionTestUtils.setField(f.store, "outboxEnabled", enabled);
            var b = DurableStoreTest.bind(f.store);
            f.store.transaction(
                    () -> {
                        var business = f.store.append(b.sessionId(), event("text.final"));
                        assertEquals(1, business.getBusinessSeq());
                        assertEquals(
                                0,
                                f.store
                                        .append(b.sessionId(), event("text.delta"))
                                        .getBusinessSeq());
                        assertEquals(
                                0,
                                f.store
                                        .append(b.sessionId(), event("audio.chunk"))
                                        .getBusinessSeq());
                        return null;
                    });
            assertEquals(3, f.store.events(b.sessionId(), 0, 100).size());
            assertEquals(3, f.store.highWater(b.sessionId()));
            assertEquals(enabled ? 1 : 0, count(f, "agent_outbox"));
            if (enabled) {
                var pending = f.store.pendingOutbox(10);
                assertEquals(1, pending.size());
                assertEquals(
                        f.store.events(b.sessionId(), 0, 100).getFirst().getEventId(),
                        pending.getFirst().id());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void maintenanceDiscardsOnlyWhenDisabledAndOptedInInBoundedBatches(
            boolean enabled, boolean discard) {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var b = DurableStoreTest.bind(f.store);
            String published =
                    f.store.transaction(
                            () -> {
                                String first =
                                        f.store
                                                .append(b.sessionId(), event("text.final"))
                                                .getEventId();
                                for (int i = 0; i < 1005; i++)
                                    f.store.append(b.sessionId(), event("text.final"));
                                return first;
                            });
            f.store.published(published);
            // Existing rows represent a previous deployment with outbox enabled.
            ReflectionTestUtils.setField(f.store, "outboxEnabled", enabled);
            ReflectionTestUtils.setField(f.store, "discardUnpublishedWhenDisabled", discard);
            var maintenance = new OutboxMaintenance(f.store, meters);
            assertEquals(enabled ? 1 : 0, meters.get("agent.outbox.enabled").gauge().value());
            maintenance.cleanup();
            boolean allowed = !enabled && discard;
            assertEquals(allowed ? 6 : 1006, count(f, "agent_outbox"));
            assertEquals(
                    allowed ? 1000 : 0, meters.get("agent.outbox.discarded").counter().count());
            maintenance.cleanup();
            maintenance.cleanup();
            assertEquals(allowed ? 1 : 1006, count(f, "agent_outbox"));
            assertEquals(
                    allowed ? 1005 : 0, meters.get("agent.outbox.discarded").counter().count());
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT published FROM agent_outbox WHERE event_id=?",
                            Integer.class,
                            published));
            assertEquals(1006, count(f, "agent_event"));
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @CsvSource({
        "default,default,false",
        "false,default,false",
        "true,default,true",
        "false,true,true",
        "true,false,false"
    })
    void applicationDefaultsFollowKafkaAndAllowExplicitOverride(
            String kafka, String outbox, boolean expected) throws IOException {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var runner = runner(f);
            if (!kafka.equals("default"))
                runner = runner.withPropertyValues("agent.kafka.enabled=" + kafka);
            if (!outbox.equals("default"))
                runner = runner.withPropertyValues("agent.outbox.enabled=" + outbox);
            runner.run(
                    context -> {
                        assertNull(context.getStartupFailure());
                        var store = context.getBean(DurableStore.class);
                        assertEquals(expected, store.outboxEnabled());
                        assertEquals(
                                false,
                                ReflectionTestUtils.getField(
                                        store, "discardUnpublishedWhenDisabled"));
                        var b = DurableStoreTest.bind(store);
                        store.accept(b, DurableStoreTest.command(1, "defaults"));
                        assertEquals(expected ? 1 : 0, count(f, "agent_outbox"));
                    });
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true,true", "true,false,false"})
    void environmentAliasesOverrideKafkaAndBindDiscard(
            boolean kafka, boolean outbox, boolean discard) throws IOException {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            runner(f)
                    .withPropertyValues(
                            "AGENT_KAFKA_ENABLED=" + kafka,
                            "AGENT_OUTBOX_ENABLED=" + outbox,
                            "AGENT_OUTBOX_DISCARD_UNPUBLISHED_WHEN_DISABLED=" + discard)
                    .run(
                            context -> {
                                assertNull(context.getStartupFailure());
                                var store = context.getBean(DurableStore.class);
                                assertEquals(outbox, store.outboxEnabled());
                                assertEquals(
                                        discard,
                                        ReflectionTestUtils.getField(
                                                store, "discardUnpublishedWhenDisabled"));
                            });
        }
    }

    @Test
    void reenablingOnlyAddsOutboxForNewEvents() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var b = DurableStoreTest.bind(f.store);
            ReflectionTestUtils.setField(f.store, "outboxEnabled", false);
            f.store.transaction(() -> f.store.append(b.sessionId(), event("text.final")));
            ReflectionTestUtils.setField(f.store, "outboxEnabled", true);
            var recent =
                    f.store.transaction(() -> f.store.append(b.sessionId(), event("text.final")));
            assertEquals(2, f.store.highWater(b.sessionId()));
            assertEquals(1, count(f, "agent_outbox"));
            assertEquals(recent.getEventId(), f.store.pendingOutbox(10).getFirst().id());
        }
    }

    private static ApplicationContextRunner runner(DurableStoreTest.Fixture f) throws IOException {
        var properties = new ResourcePropertySource("classpath:application.properties");
        return new ApplicationContextRunner()
                .withInitializer(
                        context -> {
                            context.getEnvironment().getPropertySources().addLast(properties);
                            context.getBeanFactory()
                                    .registerSingleton("agentAcl", mock(AgentAcl.class));
                        })
                .withBean(DurableStore.class, () -> f.store);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gateway", "runtime", "worker", "all"})
    void maintenanceUsesWorkerRole(String role) {
        new ApplicationContextRunner()
                .withUserConfiguration(OutboxMaintenance.class)
                .withInitializer(
                        context ->
                                context.getBeanFactory()
                                        .registerSingleton(
                                                "durableStore", mock(DurableStore.class)))
                .withBean(
                        io.micrometer.core.instrument.MeterRegistry.class, SimpleMeterRegistry::new)
                .withPropertyValues("agent.deployment.role=" + role)
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    role.equals("worker") || role.equals("all") ? 1 : 0,
                                    context.getBeansOfType(OutboxMaintenance.class).size());
                        });
    }

    private static ServerEvent.Builder event(String type) {
        return ServerEvent.newBuilder().setType(type);
    }

    private static int count(DurableStoreTest.Fixture f, String table) {
        return f.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }
}
