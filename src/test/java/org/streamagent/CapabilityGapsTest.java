package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.routing.CapabilityGaps;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import java.util.stream.Stream;

class CapabilityGapsTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f;
        final SessionSecurity security;
        final TransactionTemplate tx;

        Fixture(String backend) {
            f = new DurableStoreTest.Fixture(backend);
            security =
                    new SessionSecurity(
                            f.db,
                            new ObjectMapper(),
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            tx = new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            org.springframework.test.util.ReflectionTestUtils.setField(
                    f.store, "security", security);
        }

        CapabilityGaps service(boolean enabled, long retention, int max) {
            return new CapabilityGaps(f.db, tx, security, enabled, retention, max, 3600000);
        }

        String token(String user) throws Exception {
            return SessionSecurityTest.token(
                    "tenant",
                    user,
                    "runs:read runs:execute runs:cancel",
                    "test-issuer",
                    "test-app",
                    System.currentTimeMillis() + 3600000);
        }

        public void close() {
            f.close();
        }
    }

    @Test
    void acceptedSourcesMatchRouterAdvisorClarifications() throws Exception {
        // RouterAdvisor has no exposed source set: its private clarify helper takes literals.
        // Inspect those call sites, applying the same MODEL* normalization as the frontend.
        String advisor =
                Files.readString(
                        Path.of("src/main/java/org/streamagent/domain/routing/RouterAdvisor.java"));
        String literal = "\"(?:\\\\.|[^\"\\\\])*\"";
        var calls =
                Pattern.compile(
                                "\\bclarify\\s*\\(\\s*"
                                        + literal
                                        + "(?:\\s*\\+\\s*"
                                        + literal
                                        + ")*\\s*,\\s*\"([A-Z_]+)\"")
                        .matcher(advisor);
        var sources = new HashSet<String>();
        int matched = 0;
        while (calls.find()) {
            String source = calls.group(1);
            sources.add(source.startsWith("MODEL") ? "MODEL" : source);
            matched++;
        }
        // Count the helper declaration separately so an unparsed/new call site fails the check.
        assertEquals(
                Pattern.compile("\\bclarify\\s*\\(").matcher(advisor).results().count() - 1,
                (long) matched);
        assertEquals(
                sources,
                org.springframework.test.util.ReflectionTestUtils.getField(
                        CapabilityGaps.class, "CLARIFY_SOURCES"));
    }

    @ParameterizedTest
    @MethodSource("databases")
    void acceptsEveryClarifySource(String backend) throws Exception {
        try (var x = new Fixture(backend)) {
            var gaps = x.service(true, 604800000, 50);
            String token = x.token("alice");
            for (String source : List.of("NONE", "RULE", "DEFAULT", "MODEL", "GOAL_STATE")) {
                String text = "requirement from " + source;
                var created = gaps.create(token, text, null, source);
                assertEquals("OPEN", created.status());
                assertEquals(1, created.occurrences());
                var row =
                        gaps.listForAccount(token, "", 10).items().stream()
                                .filter(gap -> gap.gapId().equals(created.gapId()))
                                .findFirst()
                                .orElseThrow();
                assertEquals(source, row.source());
                assertEquals(text, row.requirementText());
            }
            assertEquals(5, gaps.pendingCount());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void createDeduplicateAndIsolateAccounts(String backend) throws Exception {
        try (var x = new Fixture(backend)) {
            var gaps = x.service(true, 604800000, 50);
            String alice = x.token("alice"), bob = x.token("bob");
            var first = gaps.create(alice, "  secret requirement  ", null, "NONE");
            var again = gaps.create(alice, "secret requirement", null, "MODEL");
            assertEquals(first.gapId(), again.gapId());
            assertEquals(2, again.occurrences());
            var row = gaps.listForAccount(alice, "", 10).items().getFirst();
            assertEquals("secret requirement", row.requirementText());
            assertEquals(1, row.revision());
            assertEquals(ApiAccess.hash("tenant\nalice"), row.accountHash());
            assertEquals(
                    ApiAccess.hash("secret requirement"),
                    x.f.db.queryForObject(
                            "SELECT request_hash FROM agent_capability_gap WHERE gap_id=?",
                            String.class,
                            first.gapId()));
            assertTrue(gaps.listForAccount(bob, "", 10).items().isEmpty());
            assertTrue(
                    gaps.listForAccount(bob, row.createdAt() + ":" + row.gapId(), 10)
                            .items()
                            .isEmpty());
            assertNotEquals(
                    first.gapId(), gaps.create(bob, "secret requirement", null, "RULE").gapId());
            assertEquals(2, gaps.pendingCount());
            assertEquals(2, gaps.listForAdmin("", 10).items().size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentFirstCreateUsesOneRecord(String backend) throws Exception {
        try (var x = new Fixture(backend);
                var pool = Executors.newFixedThreadPool(2)) {
            var gaps = x.service(true, 604800000, 1);
            String token = x.token("alice");
            var barrier = new CyclicBarrier(2);
            Callable<CapabilityGaps.Created> create =
                    () -> {
                        barrier.await(5, TimeUnit.SECONDS);
                        return gaps.create(token, "same request", null, "NONE");
                    };
            var a = pool.submit(create);
            var b = pool.submit(create);
            var first = a.get(10, TimeUnit.SECONDS);
            var second = b.get(10, TimeUnit.SECONDS);
            assertEquals(first.gapId(), second.gapId());
            assertEquals(Set.of(1, 2), Set.of(first.occurrences(), second.occurrences()));
            var page = gaps.listForAccount(token, "", 10);
            assertEquals(1, page.items().size());
            assertEquals(2, page.items().getFirst().occurrences());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void limitsLengthsAndSources(String backend) throws Exception {
        var database = new org.streamagent.gateway.http.DatabaseTasks();
        try (var x = new Fixture(backend)) {
            var gaps = x.service(true, 604800000, 2);
            String a = x.token("alice"), b = x.token("bob");
            for (String text : new String[] {"", "  ", "x".repeat(4001)})
                assertThrows(
                        IllegalArgumentException.class, () -> gaps.create(a, text, null, "NONE"));
            assertThrows(IllegalArgumentException.class, () -> gaps.create(a, null, null, "NONE"));
            var client =
                    org.springframework.test.web.reactive.server.WebTestClient.bindToController(
                                    new org.streamagent.gateway.security.AccountTasksController(
                                            null, database, null, gaps))
                            .build();
            for (String source :
                    new String[] {"", "USER_REQUEST", "model", "NONE'", "MODEL_UNAVAILABLE"}) {
                assertThrows(
                        IllegalArgumentException.class, () -> gaps.create(a, "ok", null, source));
                client.post()
                        .uri("/api/account/tasks/gaps")
                        .header("Authorization", a)
                        .bodyValue(Map.of("text", "ok", "source", source))
                        .exchange()
                        .expectStatus()
                        .isBadRequest();
            }
            assertThrows(IllegalArgumentException.class, () -> gaps.create(a, "ok", null, null));
            gaps.create(a, "x", null, "RULE");
            gaps.create(a, "x".repeat(4000), null, "MODEL");
            assertThrows(
                    CapabilityGaps.LimitExceeded.class,
                    () -> gaps.create(a, "third", null, "NONE"));
            assertEquals(2, gaps.create(a, "x", null, "NONE").occurrences());
            gaps.create(b, "third", null, "NONE");
        } finally {
            database.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void validatesSessionOwnership(String backend) throws Exception {
        try (var x = new Fixture(backend)) {
            var gaps = x.service(true, 604800000, 50);
            String a = x.token("alice"), b = x.token("bob");
            var session =
                    x.f.store.create(UUID.randomUUID().toString(), x.security.verify(a), "default");
            gaps.create(a, "mine", session.session_id(), "NONE");
            assertEquals(
                    session.session_id(),
                    gaps.listForAccount(a, "", 10).items().getFirst().sessionId());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> gaps.create(b, "stolen", session.session_id(), "NONE"));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> gaps.create(a, "missing", UUID.randomUUID().toString(), "NONE"));
            assertThrows(
                    IllegalArgumentException.class, () -> gaps.create(a, "bad", "bad", "NONE"));
            x.f.db.update(
                    "UPDATE agent_session SET execution_kind='API' WHERE session_id=?",
                    session.session_id());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> gaps.create(a, "api", session.session_id(), "NONE"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiryHidesAndClearsTextWithoutExtendingRetention(String backend) throws Exception {
        try (var x = new Fixture(backend)) {
            var gaps = x.service(true, 604800000, 1);
            String a = x.token("alice");
            var first = gaps.create(a, "private text", null, "NONE");
            long expiry = gaps.listForAccount(a, "", 10).items().getFirst().expiresAt();
            gaps.create(a, "private text", null, "NONE");
            assertEquals(expiry, gaps.listForAccount(a, "", 10).items().getFirst().expiresAt());
            x.f.db.update(
                    "UPDATE agent_capability_gap SET expires_at=1 WHERE gap_id=?", first.gapId());
            assertNull(gaps.listForAccount(a, "", 10).items().getFirst().requirementText());
            assertNull(gaps.listForAdmin("", 10).items().getFirst().requirementText());
            assertEquals(0, gaps.pendingCount());
            assertNotEquals(first.gapId(), gaps.create(a, "private text", null, "NONE").gapId());
            assertEquals(1, x.service(false, 604800000, 1).cleanup());
            var rows =
                    x.f.db.queryForMap(
                            "SELECT * FROM agent_capability_gap WHERE gap_id=?", first.gapId());
            assertEquals("EXPIRED", rows.get("status"));
            assertNull(rows.get("requirement_text"));
            assertEquals(2L, ((Number) rows.get("revision")).longValue());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void paginationUsesStableTimeAndIdAndRejectsInvalidQueries(String backend) throws Exception {
        try (var x = new Fixture(backend)) {
            var gaps = x.service(true, 604800000, 50);
            String a = x.token("alice");
            for (int i = 0; i < 5; i++) gaps.create(a, "request " + i, null, "NONE");
            x.f.db.update("UPDATE agent_capability_gap SET created_at=1");
            var seen = new HashSet<String>();
            String cursor = "";
            do {
                var page = gaps.listForAccount(a, cursor, 2);
                for (var row : page.items()) assertTrue(seen.add(row.gapId()));
                cursor = page.nextCursor();
            } while (cursor != null);
            assertEquals(5, seen.size());
            for (int limit : new int[] {0, 101})
                assertThrows(
                        IllegalArgumentException.class, () -> gaps.listForAccount(a, "", limit));
            assertThrows(IllegalArgumentException.class, () -> gaps.listForAdmin("broken", 10));
        }
    }

    @Test
    void disabledAndInvalidSettingsFailClosed() throws Exception {
        try (var x = new Fixture("h2")) {
            var disabled = x.service(false, 604800000, 50);
            assertThrows(
                    CapabilityGaps.Disabled.class, () -> disabled.create(null, "ok", null, "NONE"));
            assertThrows(
                    CapabilityGaps.Disabled.class, () -> disabled.listForAccount(null, "", 10));
            assertThrows(CapabilityGaps.Disabled.class, () -> disabled.listForAdmin("", 10));
            assertThrows(CapabilityGaps.Disabled.class, disabled::pendingCount);
            for (long retention : new long[] {0, -1, 365L * 86400000 + 1})
                assertThrows(IllegalArgumentException.class, () -> x.service(false, retention, 50));
            for (int max : new int[] {0, 10001})
                assertThrows(
                        IllegalArgumentException.class, () -> x.service(false, 604800000, max));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new CapabilityGaps(x.f.db, x.tx, x.security, false, 1, 1, 0));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cleanupIsBoundedToOneThousand(String backend) throws Exception {
        try (var x = new Fixture(backend)) {
            x.tx.executeWithoutResult(
                    s -> {
                        for (int i = 0; i < 1001; i++)
                            x.f.db.update(
                                    "INSERT INTO"
                                        + " agent_capability_gap(gap_id,account_hash,source,request_hash,requirement_text,status,created_at,updated_at,expires_at)"
                                        + " VALUES(?,'account','NONE','hash','private','OPEN',0,0,1)",
                                    UUID.randomUUID().toString());
                    });
            var gaps = x.service(true, 604800000, 50);
            assertEquals(1000, gaps.cleanup());
            assertEquals(1, gaps.cleanup());
            assertEquals(0, gaps.cleanup());
            assertEquals(
                    0,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_capability_gap WHERE requirement_text IS"
                                    + " NOT NULL",
                            Integer.class));
        }
    }

    @Test
    void invalidConfigurationPreventsContextStartupEvenWhenDisabled() {
        try (var x = new Fixture("h2")) {
            var runner =
                    new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                            .withBean(
                                    org.springframework.jdbc.core.JdbcTemplate.class, () -> x.f.db)
                            .withBean(TransactionTemplate.class, () -> x.tx)
                            .withBean(SessionSecurity.class, () -> x.security)
                            .withUserConfiguration(CapabilityGaps.class);
            runner.run(
                    context -> {
                        assertNull(context.getStartupFailure());
                        assertFalse(context.getBean(CapabilityGaps.class).enabled());
                    });
            for (String invalid :
                    new String[] {
                        "enabled=not-a-boolean",
                        "retention-ms=0",
                        "retention-ms=31536000001",
                        "max-open-per-account=0",
                        "max-open-per-account=10001",
                        "cleanup-delay-ms=0",
                        "cleanup-delay-ms=604800001"
                    })
                runner.withPropertyValues("agent.capability-gaps." + invalid)
                        .run(context -> assertNotNull(context.getStartupFailure(), invalid));
        }
    }
}
