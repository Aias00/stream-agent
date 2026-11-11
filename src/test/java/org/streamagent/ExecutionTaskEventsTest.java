package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.observability.TaskTelemetry;
import org.streamagent.infrastructure.output.ApiEventNotifications;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

class ExecutionTaskEventsTest {
    static class Fixture extends ExecutionTasksTest.Fixture {
        final TransactionTemplate tx;
        final ExecutionTaskEvents parentEvents;

        Fixture() throws Exception {
            tx = new TransactionTemplate(new DataSourceTransactionManager(base.db.getDataSource()));
            var notifications = new ApiEventNotifications();
            ReflectionTestUtils.setField(
                    flows,
                    "eventJournal",
                    new ExecutionEventJournal(base.db, access, base.store, notifications));
            parentEvents =
                    new ExecutionTaskEvents(
                            access,
                            base.db,
                            base.store,
                            tx,
                            (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                            notifications);
            publish(single("1"));
        }

        String completed() {
            String id = start("answer");
            flows.scan();
            complete(id, "result", "{\"answer\":\"PRIVATE_RESULT\"}");
            flows.scan();
            return id;
        }

        long high(String id) {
            return base.db.queryForObject(
                    "SELECT event_seq FROM agent_api_workflow WHERE workflow_id=?", Long.class, id);
        }

        long eventCount(String id) {
            return base.db.queryForObject(
                    "SELECT COUNT(*) FROM agent_execution_event WHERE task_id=?", Long.class, id);
        }

        ApiTaskEvents.Subscription open(String id, String consumer) {
            return parentEvents.open(caller, id, null, false, 3, consumer);
        }

        ApiTaskEvents.Batch offered(String id, String consumer) {
            var sub = open(id, consumer);
            try {
                return parentEvents.read(sub, sub.cursor());
            } finally {
                parentEvents.close(sub);
            }
        }

        void due(String id) {
            base.db.update(
                    "UPDATE agent_api_workflow SET events_expires_at=1 WHERE workflow_id=?", id);
        }

        @Override
        public void close() {
            parentEvents.notifications().close();
            events.notifications().close();
            super.close();
        }
    }

    private static final class TestDatabase extends DatabaseTasks implements AutoCloseable {}

    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebFlux
    static class HttpConfiguration {}

    @Test
    void apiOnlyDeploymentKeepsRetentionAvailableWithoutStartingAnOrchestrator() {
        new ApplicationContextRunner()
                .withUserConfiguration(ExecutionTaskEvents.class)
                .withPropertyValues(
                        "agent.api.enabled=true",
                        "agent.api.workflows-enabled=false",
                        "agent.api.executions-enabled=false")
                .withBean(ApiAccess.class, () -> mock(ApiAccess.class))
                .withBean(
                        org.springframework.jdbc.core.JdbcTemplate.class,
                        () -> mock(org.springframework.jdbc.core.JdbcTemplate.class))
                .withBean(
                        org.streamagent.infrastructure.persistence.DurableStore.class,
                        () -> mock(org.streamagent.infrastructure.persistence.DurableStore.class))
                .withBean(TransactionTemplate.class, () -> mock(TransactionTemplate.class))
                .withBean(TenantGovernance.class, () -> mock(TenantGovernance.class))
                .withBean(
                        org.streamagent.domain.security.AgentAcl.class,
                        () -> mock(org.streamagent.domain.security.AgentAcl.class))
                .withBean(DeliveryToolCatalog.class, () -> mock(DeliveryToolCatalog.class))
                .withBean(ApiEventNotifications.class, ApiEventNotifications::new)
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertNotNull(context.getBean(ExecutionTaskEvents.class));
                            assertTrue(context.getBeansOfType(ApiWorkflows.class).isEmpty());
                        });
    }

    @Test
    void parentJournalReplaysOrderedProgressAndOnlyBusinessAckAdvancesAConsumer() throws Exception {
        try (var f = new Fixture()) {
            String id = f.completed();
            long high = f.high(id);
            assertTrue(high > 2);
            var batch = f.offered(id, "food");
            assertTrue(batch.terminal());
            assertEquals(high, batch.cursor());
            assertEquals("task.accepted", batch.events().getFirst().type());
            assertEquals("task.completed", batch.events().getLast().type());
            assertEquals(
                    java.util.stream.LongStream.rangeClosed(1, high).boxed().toList(),
                    batch.events().stream().map(ApiTaskEvents.Event::sequence).toList());
            for (var event : batch.events()) {
                assertEquals("3", event.data().get("protocol_version"));
                assertEquals(id + ":" + event.sequence(), event.data().get("event_id"));
            }
            String encoded = f.access.encode(batch.events());
            for (String privateValue :
                    List.of(
                            "PRIVATE_RESULT",
                            "systemPrompt",
                            "definition_json",
                            "business_reference",
                            "resume_token"))
                assertFalse(encoded.contains(privateValue), privateValue);
            assertEquals("0", f.parentEvents.consumer(f.caller, id, "food", 3).get("last_ack_seq"));
            assertEquals(
                    Long.toString(high),
                    f.parentEvents.consumer(f.caller, id, "food", 3).get("delivered_seq"));
            var replay = f.parentEvents.open(f.caller, id, id + ":" + high, false, 3, "food");
            try {
                assertEquals(0, replay.cursor());
                assertEquals(high, f.parentEvents.read(replay, 0).events().size());
            } finally {
                f.parentEvents.close(replay);
            }
            f.parentEvents.ack(f.caller, id, "food", id + ":2", 3);
            var resumed = f.open(id, "food");
            try {
                assertEquals(2, resumed.cursor());
                assertEquals(3, f.parentEvents.read(resumed, 2).events().getFirst().sequence());
            } finally {
                f.parentEvents.close(resumed);
            }
            assertEquals(
                    "2",
                    f.parentEvents.ack(f.caller, id, "food", id + ":1", 3).get("last_ack_seq"));
            var optional = f.parentEvents.open(f.caller, id, id + ":" + high, false, 3, null);
            try {
                var tail = f.parentEvents.read(optional, high);
                assertTrue(tail.terminal());
                assertNotNull(tail.snapshot());
                assertFalse(f.access.encode(tail.snapshot()).contains("PRIVATE_RESULT"));
            } finally {
                f.parentEvents.close(optional);
            }
        }
    }

    @Test
    void ownershipProtocolPreviewScopeAndOfferedSequenceAreCheckedBeforeAck() throws Exception {
        try (var f = new Fixture()) {
            String id = f.completed();
            var sub = f.open(id, "food");
            f.parentEvents.close(sub);
            assertEquals(
                    "INVALID_EVENT_ACK",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.parentEvents.ack(f.caller, id, "food", id + ":1", 3))
                            .code);
            f.offered(id, "food");
            for (String invalid :
                    Arrays.asList(
                            null,
                            "",
                            id + ":0",
                            id + ":-1",
                            id + ":" + (f.high(id) + 1),
                            UUID.randomUUID() + ":1"))
                assertEquals(
                        "INVALID_EVENT_ACK",
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.parentEvents.ack(f.caller, id, "food", invalid, 3))
                                .code);
            f.client("foreign");
            var other = f.access.authenticate(f.key("foreign").apiKey(), "tasks:read");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.parentEvents.open(other, id, null, false, 3, null))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.parentEvents.consumer(other, id, "food", 3))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.parentEvents.ack(other, id, "food", id + ":1", 3))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.parentEvents.open(f.caller, id, null, false, 2, null))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.parentEvents.open(
                                                    f.caller,
                                                    id.toUpperCase(Locale.ROOT),
                                                    null,
                                                    false,
                                                    3,
                                                    null))
                            .status);
            assertEquals(
                    "PREVIEW_UNSUPPORTED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.parentEvents.open(f.caller, id, null, true, 3, null))
                            .code);
            String raw = f.submit(ApiWorkflowsTest.chain());
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.parentEvents.open(f.caller, raw, null, false, 3, null))
                            .status);
            var narrow =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create"), f.base.store.now() + 60000),
                            "test");
            var caller = f.access.authenticate(narrow.apiKey(), "tasks:create");
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.parentEvents.open(caller, id, null, false, 3, null))
                            .status);
            assertEquals(0, f.count("agent_api_stream_lease"));
        }
    }

    @Test
    void retentionWaitsForEveryAckAndReconnectUsesCheckpointEvenAfterPruning() throws Exception {
        try (var f = new Fixture()) {
            String id = f.completed();
            long high = f.high(id);
            f.offered(id, "food");
            f.offered(id, "audit");
            f.due(id);
            f.parentEvents.ack(f.caller, id, "food", id + ":" + high, 3);
            assertEquals(0, f.parentEvents.cleanup());
            f.parentEvents.ack(f.caller, id, "audit", id + ":2", 3);
            assertEquals(2, f.parentEvents.cleanup());
            assertEquals(high - 2, f.eventCount(id));
            assertEquals(
                    "3",
                    f.parentEvents.consumer(f.caller, id, "audit", 3).get("min_retained_sequence"));
            assertEquals(
                    "EVENT_HISTORY_EXPIRED",
                    assertThrows(ApiProblem.class, () -> f.open(id, "late")).code);
            assertEquals(
                    "EVENT_HISTORY_EXPIRED",
                    assertThrows(ApiProblem.class, () -> f.open(id, null)).code);
            var slow = f.parentEvents.open(f.caller, id, id + ":1", false, 3, "audit");
            try {
                assertEquals(2, slow.cursor());
                f.parentEvents.ack(f.caller, id, "audit", id + ":" + high, 3);
                assertEquals(high - 2, f.parentEvents.cleanup());
                var batch = f.parentEvents.read(slow, 2);
                assertTrue(batch.terminal());
                assertTrue(batch.events().isEmpty());
                assertEquals(high, batch.cursor());
                assertNotNull(batch.snapshot());
            } finally {
                f.parentEvents.close(slow);
            }
            assertEquals(
                    "PRIVATE_RESULT",
                    ((com.fasterxml.jackson.databind.JsonNode)
                                    f.executions.result(f.caller, id).get("data"))
                            .path("answer")
                            .asText());
        }
    }

    @Test
    void oldTerminalParentsReturnOnlyTheirRealSnapshotWithoutFabricatingHistory() throws Exception {
        try (var f = new Fixture()) {
            String id = f.completed();
            f.base.db.update("DELETE FROM agent_execution_event WHERE task_id=?", id);
            f.base.db.update(
                    "UPDATE agent_api_workflow SET"
                            + " event_seq=0,event_projection_json=NULL,events_expires_at=NULL WHERE"
                            + " workflow_id=?",
                    id);
            var first = f.offered(id, null);
            assertTrue(first.terminal());
            assertEquals(0, first.cursor());
            assertTrue(first.events().isEmpty());
            var visible = ApiPlatformTest.JSON.valueToTree(first.snapshot());
            assertEquals("COMPLETED", visible.path("task").path("status").asText());
            assertEquals(
                    "/api/v3/tasks/" + id + "/result",
                    visible.path("task").path("links").path("result").asText());
            assertFalse(visible.toString().contains("PRIVATE_RESULT"));
            assertFalse(visible.toString().contains("business_reference"));
            f.offered(id, null);
            assertEquals(0, f.eventCount(id));
            assertEquals(0, f.high(id));
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT event_projection_json FROM agent_api_workflow WHERE"
                                    + " workflow_id=?",
                            String.class,
                            id));
        }
    }

    @Test
    void aFreshSourceAndRotatedKeyRetainAckWhileRevokedObserversLoseReadAndRenew()
            throws Exception {
        try (var f = new Fixture()) {
            String id = f.completed();
            f.offered(id, "food");
            f.parentEvents.ack(f.caller, id, "food", id + ":2", 3);
            var old = f.open(id, null);
            var fresh = f.access.authenticate(f.key("alpha").apiKey(), "tasks:read");
            f.access.revoke("alpha", f.caller.keyId(), "test");
            try {
                assertEquals(
                        401,
                        assertThrows(ApiProblem.class, () -> f.parentEvents.read(old, 0)).status);
                assertEquals(
                        401,
                        assertThrows(ApiProblem.class, () -> f.parentEvents.renew(old)).status);
                assertEquals(
                        401,
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.parentEvents.ack(
                                                        f.caller, id, "food", id + ":3", 3))
                                .status);
                var replacement =
                        new ExecutionTaskEvents(
                                f.access,
                                f.base.db,
                                f.base.store,
                                f.tx,
                                (TenantGovernance)
                                        ReflectionTestUtils.getField(f.tasks, "governance"),
                                f.parentEvents.notifications());
                var sub = replacement.open(fresh, id, null, false, 3, "food");
                try {
                    assertEquals(2, sub.cursor());
                    assertFalse(replacement.read(sub, 2).events().isEmpty());
                } finally {
                    replacement.close(sub);
                }
            } finally {
                f.parentEvents.close(old);
            }
        }
    }

    @Test
    void parentAndLeafStreamsShareClientAndGatewayLeases() throws Exception {
        try (var f = new Fixture()) {
            String id = f.completed(), child = f.child(id, "result");
            var held = new ArrayList<ApiTaskEvents.Subscription>();
            try {
                for (int i = 0; i < 4; i++)
                    held.add(f.events.open(f.caller, child, null, false, 1));
                for (int i = 0; i < 4; i++) held.add(f.open(id, null));
                assertEquals(
                        "STREAM_LIMITED",
                        assertThrows(ApiProblem.class, () -> f.open(id, null)).code);
                assertEquals(
                        "STREAM_LIMITED",
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.events.open(f.caller, child, null, false, 1))
                                .code);
            } finally {
                held.forEach(f.parentEvents::close);
            }
            var probe = f.open(id, null);
            String gateway =
                    f.base.db.queryForObject(
                            "SELECT gateway_id FROM agent_api_stream_lease WHERE stream_id=?",
                            String.class,
                            probe.id());
            f.parentEvents.close(probe);
            // The existing shared table is the authority across source instances and transports.
            for (int i = 0; i < 128; i++) {
                String client = "other-" + (i / 8);
                if (i % 8 == 0) f.client(client);
                f.base.db.update(
                        "INSERT INTO"
                            + " agent_api_stream_lease(stream_id,gateway_id,client_id,lease_until)"
                            + " VALUES(?,?,?,?)",
                        UUID.randomUUID().toString(),
                        gateway,
                        client,
                        f.base.store.now() + 60000);
            }
            assertEquals(
                    "STREAM_LIMITED", assertThrows(ApiProblem.class, () -> f.open(id, null)).code);
            assertEquals(
                    "STREAM_LIMITED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.open(f.caller, child, null, false, 1))
                            .code);
            f.base.db.update("DELETE FROM agent_api_stream_lease");
        }
    }

    @Test
    void pagesAndRetentionStayBoundedAndExpiredLeaseCannotRead() throws Exception {
        try (var f = new Fixture()) {
            String id = f.completed();
            long high = f.high(id);
            ReflectionTestUtils.setField(f.parentEvents, "pageBytes", 4096);
            ReflectionTestUtils.setField(f.parentEvents, "maxFrameBytes", 4096);
            ReflectionTestUtils.setField(f.parentEvents, "cleanupBatch", 2);
            var sub = f.open(id, null);
            long cursor = 0;
            var seen = new ArrayList<Long>();
            try {
                while (cursor < high) {
                    var batch = f.parentEvents.read(sub, cursor);
                    assertTrue(batch.cursor() > cursor);
                    seen.addAll(
                            batch.events().stream().map(ApiTaskEvents.Event::sequence).toList());
                    cursor = batch.cursor();
                }
                assertEquals(high, seen.size());
                f.base.db.update(
                        "UPDATE agent_api_stream_lease SET lease_until=1 WHERE stream_id=?",
                        sub.id());
                assertEquals(
                        "STREAM_LEASE_EXPIRED",
                        assertThrows(ApiProblem.class, () -> f.parentEvents.read(sub, high)).code);
            } finally {
                f.parentEvents.close(sub);
            }
            f.due(id);
            long removed = 0;
            while (f.eventCount(id) > 0) {
                int count = f.parentEvents.cleanup();
                assertTrue(count > 0 && count <= 2);
                removed += count;
            }
            assertEquals(high, removed);
        }
    }

    @Test
    void ackObservationsJoinTheParentTraceAndWaitForTheOutermostCommit() throws Exception {
        try (var f = new Fixture()) {
            String id = f.completed();
            f.offered(id, "private-consumer");
            var committed = mock(TaskTelemetry.Observation.class);
            var rollback = mock(TaskTelemetry.Observation.class);
            var telemetry = mock(TaskTelemetry.class);
            when(telemetry.start(eq("agent.api.ack"), any(TaskTelemetry.Link.class)))
                    .thenReturn(committed, rollback);
            ReflectionTestUtils.setField(f.parentEvents, "telemetry", telemetry);
            f.base.store.transaction(
                    () -> {
                        f.parentEvents.ack(f.caller, id, "private-consumer", id + ":1", 3);
                        verify(committed, never()).close();
                        return true;
                    });
            verify(committed).tag("ack.outcome", "committed");
            verify(committed).close();
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.parentEvents.ack(
                                                f.caller, id, "private-consumer", id + ":2", 3);
                                        verify(rollback, never()).close();
                                        throw new IllegalStateException("rollback fixture");
                                    }));
            verify(rollback).tag("ack.outcome", "rollback");
            verify(rollback, never()).tag("ack.outcome", "committed");
            assertEquals(
                    "1",
                    f.parentEvents
                            .consumer(f.caller, id, "private-consumer", 3)
                            .get("last_ack_seq"));
            var links = org.mockito.ArgumentCaptor.forClass(TaskTelemetry.Link.class);
            verify(telemetry, times(2)).start(eq("agent.api.ack"), links.capture());
            for (var link : links.getAllValues()) {
                assertEquals(ApiWorkflowsTest.PARENT, link.parent());
                assertEquals(id, link.attributes().get("workflow.id"));
                assertEquals("3", link.attributes().get("api.protocol_version"));
                assertFalse(link.toString().contains("private-consumer"));
            }
        }
    }

    @Test
    void parentHttpEventsAndAckUseTheSameAuthenticationCursorAndErrorContract() throws Exception {
        try (var f = new Fixture();
                var database = new TestDatabase();
                var httpContext = new AnnotationConfigApplicationContext()) {
            String id = f.completed();
            var streams =
                    new ApiEventStreams(
                            f.events, database, Duration.ofSeconds(5), Duration.ofSeconds(1));
            var controller =
                    new ExecutionApiController(
                            database,
                            f.access,
                            f.definitions,
                            f.executions,
                            new ApiTransport(false));
            ReflectionTestUtils.setField(controller, "eventLog", f.parentEvents);
            ReflectionTestUtils.setField(controller, "eventStreams", streams);
            httpContext.register(HttpConfiguration.class);
            TestPropertyValues.of(
                            "agent.api.enabled=true",
                            "agent.api.executions-enabled=true",
                            "agent.deployment.role=gateway")
                    .applyTo(httpContext);
            httpContext.registerBean(ExecutionTaskEvents.class, () -> f.parentEvents);
            httpContext.registerBean(ApiEventStreams.class, () -> streams);
            httpContext.registerBean(
                    ExecutionInteractions.class, () -> mock(ExecutionInteractions.class));
            httpContext.registerBean(ExecutionApiController.class, () -> controller);
            httpContext.registerBean(ApiProblems.class);
            httpContext.refresh();
            var http =
                    WebTestClient.bindToApplicationContext(httpContext)
                            .configureClient()
                            .baseUrl("https://example.test")
                            .responseTimeout(Duration.ofSeconds(5))
                            .build();
            String path = "/api/v3/tasks/" + id, key = f.credential.apiKey();
            http.get()
                    .uri(path + "/events?preview=true")
                    .header("X-API-Key", key)
                    .exchange()
                    .expectStatus()
                    .isBadRequest()
                    .expectBody()
                    .jsonPath("$.code")
                    .isEqualTo("PREVIEW_UNSUPPORTED");
            http.get()
                    .uri(path + "/events")
                    .header("X-API-Key", key)
                    .header("Last-Event-ID", id + ":1", id + ":2")
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            http.get()
                    .uri(path + "/events?consumer=food")
                    .header("X-API-Key", key)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectHeader()
                    .valueEquals("X-Accel-Buffering", "no")
                    .expectBody(String.class)
                    .value(
                            body -> {
                                assertTrue(body.contains("event:task.completed"));
                                assertTrue(body.contains("\"protocol_version\":\"3\""));
                                assertFalse(body.contains("PRIVATE_RESULT"));
                            });
            http.get()
                    .uri(path + "/consumers/food")
                    .header("X-API-Key", key)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.last_ack_seq")
                    .isEqualTo("0");
            http.post()
                    .uri(path + "/consumers/food/ack")
                    .header("X-API-Key", key)
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .bodyValue(Map.of("event_id", id + ":" + f.high(id)))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.last_ack_seq")
                    .isEqualTo(Long.toString(f.high(id)));
            http.get().uri(path + "/events").exchange().expectStatus().isUnauthorized();
            assertEquals(0, f.count("agent_api_stream_lease"));
        }
    }

    @Test
    void cancellingSseAdmissionClosesLateParentAndLeafLeasesWithoutInterruptingJdbc()
            throws Exception {
        try (var f = new Fixture();
                var database = new TestDatabase()) {
            String parent = f.completed(), leaf = f.child(parent, "result");
            var streams = new ApiEventStreams(f.events, database);
            for (boolean parentSource : List.of(false, true)) {
                TaskEventSource source =
                        spy(parentSource ? (TaskEventSource) f.parentEvents : f.events);
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var finished = new CountDownLatch(1);
                var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
                var delivered = new java.util.concurrent.atomic.AtomicBoolean();
                var opened =
                        new java.util.concurrent.atomic.AtomicReference<
                                ApiTaskEvents.Subscription>();
                var pending =
                        streams.response(
                                        source,
                                        () -> {
                                            entered.countDown();
                                            try {
                                                release.await(5, TimeUnit.SECONDS);
                                            } catch (InterruptedException ex) {
                                                interrupted.set(true);
                                                throw ex;
                                            }
                                            var sub =
                                                    source.open(
                                                            f.caller,
                                                            parentSource ? parent : leaf,
                                                            null,
                                                            false,
                                                            parentSource ? 3 : 1,
                                                            null);
                                            opened.set(sub);
                                            finished.countDown();
                                            return sub;
                                        })
                                .subscribe(ignored -> delivered.set(true));
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    pending.dispose();
                    release.countDown();
                    assertTrue(finished.await(5, TimeUnit.SECONDS));
                    verify(source, timeout(5000).atLeastOnce()).close(opened.get());
                    org.awaitility.Awaitility.await()
                            .atMost(Duration.ofSeconds(5))
                            .untilAsserted(
                                    () -> assertEquals(0, f.count("agent_api_stream_lease")));
                    assertFalse(interrupted.get());
                    assertFalse(delivered.get());
                    verify(source, never()).read(any(), anyLong());
                } finally {
                    release.countDown();
                    pending.dispose();
                }
            }
        }
    }

    @Test
    void cancellingAtTheResponseHandoffReleasesTheLeaseBeforeAnyBodySubscription()
            throws Exception {
        try (var f = new Fixture();
                var database = new TestDatabase()) {
            String id = f.completed();
            var source = spy(f.parentEvents);
            var streams = new ApiEventStreams(f.events, database);
            var received = new CountDownLatch(1);
            var opened =
                    new java.util.concurrent.atomic.AtomicReference<ApiTaskEvents.Subscription>();
            streams.response(
                            source,
                            () -> {
                                var sub = source.open(f.caller, id, null, false, 3, null);
                                opened.set(sub);
                                return sub;
                            })
                    .subscribe(
                            new reactor.core.publisher.BaseSubscriber<
                                    org.springframework.http.ResponseEntity<?>>() {
                                @Override
                                protected void hookOnNext(
                                        org.springframework.http.ResponseEntity<?> response) {
                                    cancel();
                                    received.countDown();
                                }
                            });
            assertTrue(received.await(5, TimeUnit.SECONDS));
            verify(source, timeout(5000).atLeastOnce()).close(opened.get());
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertEquals(0, f.count("agent_api_stream_lease")));
            verify(source, never()).read(any(), anyLong());
        }
    }

    @Test
    void cancellingTheSseBodyImmediatelyStillReleasesItsAdmissionLease() throws Exception {
        try (var f = new Fixture();
                var database = new TestDatabase()) {
            String id = f.completed();
            var source = spy(f.parentEvents);
            var streams = new ApiEventStreams(f.events, database);
            var opened =
                    new java.util.concurrent.atomic.AtomicReference<ApiTaskEvents.Subscription>();
            var response =
                    streams.response(
                                    source,
                                    () -> {
                                        var sub = source.open(f.caller, id, null, false, 3, null);
                                        opened.set(sub);
                                        return sub;
                                    })
                            .block(Duration.ofSeconds(5));
            assertNotNull(response);
            assertNotNull(response.getBody());
            response.getBody()
                    .subscribe(
                            new reactor.core.publisher.BaseSubscriber<
                                    org.springframework.http.codec.ServerSentEvent<
                                            Map<String, Object>>>() {
                                @Override
                                protected void hookOnSubscribe(
                                        org.reactivestreams.Subscription subscription) {
                                    cancel();
                                }
                            });
            verify(source, timeout(5000).atLeastOnce()).close(opened.get());
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertEquals(0, f.count("agent_api_stream_lease")));
        }
    }
}
