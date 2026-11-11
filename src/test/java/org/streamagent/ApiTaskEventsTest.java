package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.*;
import org.streamagent.proto.ServerEvent;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

class ApiTaskEventsTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private record Task(String id, String run) {}

    private static ApiAccess.Principal principal(ApiPlatformTest.Fixture f, String client) {
        return f.access.authenticate(f.key(client).apiKey(), "tasks:create");
    }

    private static Task submit(ApiPlatformTest.Fixture f, ApiAccess.Principal caller, String key) {
        String id = (String) f.tasks.submit(caller, key, f.request()).get("id");
        return new Task(
                id,
                f.base.db.queryForObject(
                        "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id));
    }

    private static ServerEvent delta(String text) {
        return ServerEvent.newBuilder().setType("text.delta").setText(text).build();
    }

    private static List<String> types(ApiTaskEvents.Batch batch) {
        return batch.events().stream().map(ApiTaskEvents.Event::type).toList();
    }

    private static Map<?, ?> map(Object value) {
        if (value instanceof com.fasterxml.jackson.databind.JsonNode node)
            return ApiPlatformTest.JSON.convertValue(node, Map.class);
        assertInstanceOf(Map.class, value);
        return (Map<?, ?>) value;
    }

    @ParameterizedTest
    @MethodSource("databases")
    void committedLifecycleReplaysAndResumeReturnsOnlyUnseenEvents(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = principal(f, "alpha");
            var task = submit(f, caller, "lifecycle");
            var subscription = f.events.open(caller, task.id(), null, true);
            try {
                var accepted = f.events.read(subscription, subscription.cursor());
                assertEquals(List.of("task.accepted"), types(accepted));
                assertEquals(1, accepted.cursor());
                assertFalse(accepted.terminal());
                assertFalse(
                        f.access.encode(accepted).contains("hello"),
                        "Native run.created input is not a public status event field");
                var run = f.base.store.claim(task.run(), "worker", 60000);
                assertNotNull(run);
                assertTrue(f.base.store.output(run, delta("{\"answer\":\"ok\"}")));
                f.base.store.complete(run, "{\"answer\":\"ok\"}");
                var remaining = f.events.read(subscription, accepted.cursor());
                assertEquals(
                        List.of("task.running", "task.preview", "task.completed"),
                        types(remaining));
                assertTrue(remaining.terminal());
                assertEquals(
                        List.of(2L, 3L, 4L),
                        remaining.events().stream().map(ApiTaskEvents.Event::sequence).toList());
                assertEquals("UNVALIDATED", remaining.events().get(1).data().get("validation"));
                var result = map(remaining.events().getLast().data().get("result"));
                assertEquals("VALIDATED", result.get("validation"));
                assertEquals("ok", map(result.get("data")).get("answer"));
                String encoded = f.access.encode(remaining.events());
                assertFalse(encoded.contains("session_id"));
                assertFalse(encoded.contains("resume_token"));
                assertFalse(encoded.contains(task.run()));
            } finally {
                f.events.close(subscription);
            }
            var resumed = f.events.open(caller, task.id(), task.id() + ":3", true);
            try {
                var completed = f.events.read(resumed, resumed.cursor());
                assertEquals(List.of("task.completed"), types(completed));
                assertTrue(completed.terminal());
            } finally {
                f.events.close(resumed);
            }
            var consumed = f.events.open(caller, task.id(), task.id() + ":4", true);
            try {
                var snapshot = f.events.read(consumed, consumed.cursor());
                assertTrue(snapshot.events().isEmpty());
                assertTrue(snapshot.terminal());
                assertEquals("COMPLETED", map(snapshot.snapshot().get("task")).get("status"));
                assertEquals("VALIDATED", map(snapshot.snapshot().get("result")).get("validation"));
            } finally {
                f.events.close(consumed);
            }
            assertEquals(
                    1, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void previewsAreOptInAndInvalidFinalOutputDoesNotLeakThroughStatusEvents(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = principal(f, "alpha");
            var task = submit(f, caller, "invalid-output");
            var run = f.base.store.claim(task.run(), "worker", 60000);
            assertNotNull(run);
            f.base.store.output(run, delta("private unvalidated preview"));
            var subscription = f.events.open(caller, task.id(), null, false);
            try {
                var running = f.events.read(subscription, 0);
                assertEquals(List.of("task.accepted", "task.running"), types(running));
                assertEquals(
                        3,
                        running.cursor(),
                        "Hidden previews must still advance the replay cursor");
                assertFalse(f.access.encode(running).contains("private unvalidated preview"));
                f.base.store.complete(run, "private invalid final result");
                var failed = f.events.read(subscription, running.cursor());
                assertEquals(List.of("task.failed"), types(failed));
                assertTrue(failed.terminal());
                assertEquals(
                        "RESULT_SCHEMA_INVALID", failed.events().getFirst().data().get("error"));
                assertFalse(f.access.encode(failed).contains("private invalid final result"));
                assertNull(failed.snapshot());
            } finally {
                f.events.close(subscription);
            }
            var preview = f.events.open(caller, task.id(), task.id() + ":2", true);
            try {
                assertEquals(
                        "private unvalidated preview",
                        f.events.read(preview, 2).events().getFirst().data().get("delta"));
            } finally {
                f.events.close(preview);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void streamOwnershipScopeAndTaskScopedCursorsAreCheckedBeforeSubscription(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            f.client("beta");
            var caller = principal(f, "alpha");
            var other = principal(f, "beta");
            var task = submit(f, caller, "owned");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.open(other, task.id(), null, false))
                            .status);
            for (String cursor :
                    List.of(
                            "",
                            "1",
                            task.id() + ":0",
                            task.id() + ":-1",
                            task.id() + ":2",
                            task.id() + ":9223372036854775808",
                            UUID.randomUUID() + ":1"))
                assertEquals(
                        400,
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.events.open(caller, task.id(), cursor, false))
                                .status,
                        cursor);
            var key =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create"), System.currentTimeMillis() + 3600000),
                            "admin");
            var noRead = f.access.authenticate(key.apiKey(), "tasks:create");
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.events.open(noRead, task.id(), null, false))
                            .status);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_stream_lease", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void longLivedReadsRecheckCredentialsAndScopeWithoutChargingRequestRate(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var client = f.client("alpha");
            var key = f.key("alpha");
            var caller = f.access.authenticate(key.apiKey(), "tasks:create");
            var task = submit(f, caller, "revocation");
            var subscription = f.events.open(caller, task.id(), null, false);
            try {
                int count =
                        f.base.db.queryForObject(
                                "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'",
                                Integer.class);
                f.events.read(subscription, 0);
                f.events.read(subscription, 1);
                assertEquals(
                        count,
                        f.base.db.queryForObject(
                                "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'",
                                Integer.class));
                f.access.revoke("alpha", key.credential().id(), "admin");
                assertEquals(
                        401,
                        assertThrows(ApiProblem.class, () -> f.events.read(subscription, 1))
                                .status);
            } finally {
                f.events.close(subscription);
            }
            var second = f.key("alpha");
            var next = f.access.authenticate(second.apiKey(), "tasks:read");
            var expired = f.events.open(next, task.id(), null, false);
            try {
                f.base.db.update(
                        "UPDATE agent_api_key SET expires_at=1 WHERE key_id=?",
                        second.credential().id());
                assertEquals(
                        401,
                        assertThrows(ApiProblem.class, () -> f.events.read(expired, 0)).status);
            } finally {
                f.events.close(expired);
            }
            var third = principal(f, "alpha");
            var scoped = f.events.open(third, task.id(), null, false);
            try {
                f.access.save(
                        new ApiAccess.Client(
                                client.id(),
                                client.name(),
                                client.environment(),
                                true,
                                client.revision(),
                                client.grants(),
                                Set.of("tasks:create"),
                                client.maxPending(),
                                client.maxRunning(),
                                client.requestsPerMinute(),
                                client.dailyTokens(),
                                client.maxTaskSeconds()),
                        "admin");
                assertEquals(
                        403, assertThrows(ApiProblem.class, () -> f.events.read(scoped, 0)).status);
            } finally {
                f.events.close(scoped);
            }
            assertEquals(
                    "CREATED",
                    f.base.store.run(task.run()).status(),
                    "Closing observation must not cancel generation");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void applicationStreamLimitIsSharedAcrossKeysAndAbandonedLeasesExpire(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var first = principal(f, "alpha");
            var second = principal(f, "alpha");
            var task = submit(f, first, "leases");
            var subscriptions = new ArrayList<ApiTaskEvents.Subscription>();
            try {
                for (int i = 0; i < 8; i++)
                    subscriptions.add(
                            f.events.open(i % 2 == 0 ? first : second, task.id(), null, false));
                assertEquals(
                        429,
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.events.open(second, task.id(), null, false))
                                .status);
                var closed = subscriptions.removeFirst();
                f.events.close(closed);
                subscriptions.add(f.events.open(second, task.id(), null, false));
                var abandoned = subscriptions.removeFirst();
                f.base.db.update(
                        "UPDATE agent_api_stream_lease SET lease_until=1 WHERE stream_id=?",
                        abandoned.id());
                assertEquals(
                        "STREAM_LEASE_EXPIRED",
                        assertThrows(ApiProblem.class, () -> f.events.read(abandoned, 0)).code);
                subscriptions.add(f.events.open(first, task.id(), null, false));
                assertEquals(
                        8,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_stream_lease", Integer.class));
            } finally {
                for (var subscription : subscriptions) f.events.close(subscription);
            }
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_stream_lease", Integer.class));
            assertEquals("CREATED", f.base.store.run(task.run()).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void leaseRenewalRefreshesLiveSubscriptionsWithoutChargingRateAndCannotResurrectClosedOnes(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = principal(f, "alpha");
            var task = submit(f, caller, "renewal");
            var subscription = f.events.open(caller, task.id(), null, false);
            try {
                int count =
                        f.base.db.queryForObject(
                                "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'",
                                Integer.class);
                long shortened = f.base.store.now() + 5000;
                f.base.db.update(
                        "UPDATE agent_api_stream_lease SET lease_until=? WHERE stream_id=?",
                        shortened,
                        subscription.id());
                f.events.renew(subscription);
                long extended =
                        f.base.db.queryForObject(
                                "SELECT lease_until FROM agent_api_stream_lease WHERE stream_id=?",
                                Long.class,
                                subscription.id());
                assertTrue(
                        extended >= shortened + 20000,
                        "A short live lease should be renewed for approximately 30 seconds");
                assertTrue(extended <= f.base.store.now() + 31000);
                f.events.renew(subscription);
                assertEquals(
                        count,
                        f.base.db.queryForObject(
                                "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'",
                                Integer.class));
                f.events.close(subscription);
                assertEquals(
                        "STREAM_LEASE_EXPIRED",
                        assertThrows(ApiProblem.class, () -> f.events.read(subscription, 0)).code);
                assertEquals(
                        "STREAM_LEASE_EXPIRED",
                        assertThrows(ApiProblem.class, () -> f.events.renew(subscription)).code);
                assertEquals(
                        0,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_stream_lease WHERE stream_id=?",
                                Integer.class,
                                subscription.id()));
                assertEquals("CREATED", f.base.store.run(task.run()).status());
            } finally {
                f.events.close(subscription);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void streamLifetimeReleasesLeaseEvenWhenSubscriberStopsRequestingFrames(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = principal(f, "alpha");
            var task = submit(f, caller, "slow-observer");
            var subscription = f.events.open(caller, task.id(), null, false);
            var database = new org.streamagent.gateway.http.DatabaseTasks();
            var completed = new CountDownLatch(1);
            var received = new AtomicInteger();
            var error = new AtomicReference<Throwable>();
            var first =
                    new AtomicReference<
                            org.springframework.http.codec.ServerSentEvent<Map<String, Object>>>();
            var subscriber =
                    new reactor.core.publisher.BaseSubscriber<
                            org.springframework.http.codec.ServerSentEvent<Map<String, Object>>>() {
                        @Override
                        protected void hookOnSubscribe(org.reactivestreams.Subscription ignored) {
                            request(1);
                        }

                        @Override
                        protected void hookOnNext(
                                org.springframework.http.codec.ServerSentEvent<Map<String, Object>>
                                        frame) {
                            received.incrementAndGet();
                            first.compareAndSet(null, frame);
                        }

                        @Override
                        protected void hookOnComplete() {
                            completed.countDown();
                        }

                        @Override
                        protected void hookOnError(Throwable failure) {
                            error.set(failure);
                        }
                    };
            try {
                var streams =
                        new org.streamagent.gateway.api.ApiEventStreams(
                                f.events, database, Duration.ofMillis(250), Duration.ofMillis(50));
                streams.stream(subscription).subscribe(subscriber);
                assertTrue(
                        completed.await(3, TimeUnit.SECONDS),
                        () ->
                                "A lifetime timeout must complete without further downstream"
                                        + " demand; error="
                                        + error.get());
                assertNull(error.get());
                assertEquals(1, received.get());
                assertNotNull(first.get());
                assertEquals("connected", first.get().comment());
                assertEquals(
                        0,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_stream_lease WHERE stream_id=?",
                                Integer.class,
                                subscription.id()));
                assertEquals(
                        "CREATED",
                        f.base.store.run(task.run()).status(),
                        "Ending observation must not cancel or start the queued task");
            } finally {
                subscriber.cancel();
                f.events.close(subscription);
                database.close();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void projectionRollsBackWithNativeOutputAndStaleWorkersCannotPublishEvents(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = principal(f, "alpha");
            var task = submit(f, caller, "fencing");
            var run = f.base.store.claim(task.run(), "worker", 60000);
            assertNotNull(run);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.sessionTransaction(
                                    run.sessionId(),
                                    () -> {
                                        assertTrue(
                                                f.base.store.output(
                                                        run, delta("rolled-back-fragment")));
                                        throw new IllegalStateException("rollback fixture");
                                    }));
            var subscription = f.events.open(caller, task.id(), null, true);
            try {
                var batch = f.events.read(subscription, 0);
                assertEquals(List.of("task.accepted", "task.running"), types(batch));
                assertEquals(2, batch.cursor());
                f.tasks.cancel(caller, task.id());
                assertFalse(f.base.store.output(run, delta("stale-worker-fragment")));
                var cancelled = f.events.read(subscription, batch.cursor());
                assertEquals(List.of("task.cancelled"), types(cancelled));
                assertTrue(cancelled.terminal());
                assertFalse(f.access.encode(cancelled).contains("stale-worker-fragment"));
                assertEquals(3, cancelled.cursor());
            } finally {
                f.events.close(subscription);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiryAndNativeFailuresPublishSafeTerminalEventsAndLegacyResultsRemainReadable(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = principal(f, "alpha");
            var expired = submit(f, caller, "expired");
            f.base.db.update("UPDATE agent_api_task SET deadline=1 WHERE task_id=?", expired.id());
            f.tasks.expire();
            var expiry = f.events.open(caller, expired.id(), null, false);
            try {
                var batch = f.events.read(expiry, 0);
                assertTrue(batch.terminal());
                assertEquals("task.expired", batch.events().getLast().type());
                assertEquals(
                        "TASK_DEADLINE_EXCEEDED", batch.events().getLast().data().get("error"));
            } finally {
                f.events.close(expiry);
            }
            var failed = submit(f, caller, "failed");
            var running = f.base.store.claim(failed.run(), "worker", 60000);
            assertNotNull(running);
            f.base.store.fail(running, "private upstream failure message");
            var failure = f.events.open(caller, failed.id(), null, true);
            try {
                var batch = f.events.read(failure, 0);
                assertTrue(batch.terminal());
                assertEquals("task.failed", batch.events().getLast().type());
                assertEquals("EXECUTION_FAILED", batch.events().getLast().data().get("error"));
                assertFalse(f.access.encode(batch).contains("private upstream failure message"));
            } finally {
                f.events.close(failure);
            }
            var old = submit(f, caller, "legacy");
            f.base.store.complete(
                    f.base.store.claim(old.run(), "worker", 60000), "{\"answer\":\"persisted\"}");
            f.base.db.update("DELETE FROM agent_api_task_event WHERE task_id=?", old.id());
            f.base.db.update("UPDATE agent_api_task SET event_seq=0 WHERE task_id=?", old.id());
            var legacy = f.events.open(caller, old.id(), null, false);
            try {
                var batch = f.events.read(legacy, 0);
                assertTrue(batch.terminal());
                assertTrue(batch.events().isEmpty());
                assertEquals(0, batch.cursor());
                assertEquals("COMPLETED", map(batch.snapshot().get("task")).get("status"));
                assertEquals(
                        "persisted",
                        map(map(batch.snapshot().get("result")).get("data")).get("answer"));
            } finally {
                f.events.close(legacy);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void batchBoundariesDrainAllCommittedEventsBeforeClosingTheStream(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var caller = principal(f, "alpha");
            var task = submit(f, caller, "paging");
            var run = f.base.store.claim(task.run(), "worker", 60000);
            assertNotNull(run);
            assertTrue(f.base.store.output(run, delta("{\"answer\":\"")));
            for (int i = 0; i < 70; i++) assertTrue(f.base.store.output(run, delta("a")));
            assertTrue(f.base.store.output(run, delta("\"}")));
            f.base.store.complete(run, "{\"answer\":\"" + "a".repeat(70) + "\"}");
            var subscription = f.events.open(caller, task.id(), null, true);
            try {
                var first = f.events.read(subscription, 0);
                assertEquals(64, first.events().size());
                assertEquals(64, first.cursor());
                assertFalse(first.terminal());
                var last = f.events.read(subscription, first.cursor());
                assertTrue(last.terminal());
                assertEquals("task.completed", last.events().getLast().type());
                assertEquals(75, last.cursor());
                assertEquals(11, last.events().size());
            } finally {
                f.events.close(subscription);
            }
        }
    }
}
