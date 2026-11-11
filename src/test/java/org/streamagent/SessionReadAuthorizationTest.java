package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.http.MetricsController;
import org.streamagent.gateway.http.SessionController;
import org.streamagent.gateway.security.GovernanceController;
import org.streamagent.infrastructure.observability.TaskMetrics;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import java.util.stream.Stream;

class SessionReadAuthorizationTest {
    enum Endpoint {
        SNAPSHOT,
        METRICS,
        USAGE,
        REVOKE
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static Stream<Arguments> requests() {
        return DurableStoreTest.databases()
                .flatMap(
                        backend ->
                                Arrays.stream(Endpoint.values())
                                        .map(endpoint -> Arguments.of(backend, endpoint)));
    }

    /** Pause at a real boundary without replacing the underlying authorization or JDBC work. */
    static final class Gate {
        final CountDownLatch arrived = new CountDownLatch(1), resume = new CountDownLatch(1);

        void pause() {
            arrived.countDown();
            await(resume);
        }

        static void await(CountDownLatch latch) {
            try {
                if (!latch.await(10, TimeUnit.SECONDS))
                    throw new IllegalStateException("authorization test timed out");
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ex);
            }
        }
    }

    static final class ObservedStore extends DurableStore {
        volatile Gate afterAuthentication;
        volatile CountDownLatch attempted;

        ObservedStore(JdbcTemplate db, TransactionTemplate tx) {
            super(db, tx, new ObjectMapper());
        }

        @Override
        public <T> T sessionTransaction(String session, Supplier<T> work) {
            var signal = attempted;
            if (signal != null) signal.countDown();
            return super.sessionTransaction(session, work);
        }

        @Override
        public void authenticate(String session, String token, String stream) {
            super.authenticate(session, token, stream);
            var gate = afterAuthentication;
            if (gate != null) gate.pause();
        }
    }

    static final class ObservedSecurity extends SessionSecurity {
        volatile Gate afterAuthorization;
        volatile CountDownLatch attempted;

        ObservedSecurity(JdbcTemplate db) {
            super(
                    db,
                    new ObjectMapper(),
                    true,
                    SessionSecurityTest.SECRET,
                    "test-issuer",
                    "test-app");
        }

        @Override
        public void require(String session, String permission) {
            super.require(session, permission);
            var signal = attempted;
            if (signal != null) signal.countDown();
            var gate = afterAuthorization;
            if (gate != null) gate.pause();
        }
    }

    static final class ObservedGovernance extends TenantGovernance {
        volatile CountDownLatch attempted;

        ObservedGovernance(JdbcTemplate db, TransactionTemplate tx) {
            super(db, tx, true, 4, 1000, 2000);
        }

        @Override
        public <T> T session(String session, Supplier<T> work) {
            var signal = attempted;
            if (signal != null) signal.countDown();
            return super.session(session, work);
        }
    }

    static final class Harness implements AutoCloseable {
        final DurableStoreTest.Fixture fixture;
        final TransactionTemplate tx;
        final ObservedStore store;
        final ObservedSecurity security;
        final ObservedGovernance governance;
        final DurableStore.Credentials credentials;
        final DatabaseTasks tasks = new DatabaseTasks();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        final List<Gate> gates = new ArrayList<>();
        final SessionController sessions;
        final MetricsController metrics;
        final GovernanceController tenants;

        Harness(String backend) {
            fixture = new DurableStoreTest.Fixture(backend);
            tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(fixture.db.getDataSource()));
            store = new ObservedStore(fixture.db, tx);
            security = new ObservedSecurity(fixture.db);
            governance = new ObservedGovernance(fixture.db, tx);
            ReflectionTestUtils.setField(governance, "store", store);
            ReflectionTestUtils.setField(store, "security", security);
            ReflectionTestUtils.setField(store, "governance", governance);
            // Session owners can revoke themselves without runs:cancel; that contract remains
            // unchanged.
            credentials =
                    store.create(
                            "read_authorization",
                            new SessionSecurity.Identity(
                                    "read-tenant",
                                    "alice",
                                    Set.of("runs:read", "runs:execute", "tenant:usage"),
                                    Map.of(),
                                    System.currentTimeMillis() + 60000));
            var binding =
                    store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            store.accept(binding, DurableStoreTest.command(1, "PRIVATE_AUTHORIZATION_TEST_TEXT"));
            sessions = new SessionController(store, tasks);
            ReflectionTestUtils.setField(sessions, "security", security);
            metrics =
                    new MetricsController(
                            store, tasks, new TaskMetrics(fixture.db, meters), "test-admin");
            ReflectionTestUtils.setField(metrics, "security", security);
            tenants = new GovernanceController(governance, security, store, tasks, "test-admin");
        }

        Gate gate() {
            var gate = new Gate();
            gates.add(gate);
            return gate;
        }

        Mono<?> request(Endpoint endpoint) {
            String session = credentials.session_id(),
                    token = "Bearer " + credentials.resume_token(),
                    stream = credentials.client_stream_id();
            return switch (endpoint) {
                case SNAPSHOT -> sessions.snapshot(session, token, stream);
                case METRICS -> metrics.session(session, token, stream);
                case USAGE -> tenants.usage(session, token, stream);
                case REVOKE -> sessions.revoke(session, token, stream);
            };
        }

        Future<Object> submit(Endpoint endpoint) {
            return threads.submit(() -> request(endpoint).block(Duration.ofSeconds(15)));
        }

        void block() {
            governance.block("read-tenant", "alice", true);
        }

        void clearObservers() {
            security.afterAuthorization = null;
            security.attempted = null;
            store.afterAuthentication = null;
            store.attempted = null;
            governance.attempted = null;
        }

        @Override
        public void close() {
            gates.forEach(gate -> gate.resume.countDown());
            clearObservers();
            threads.close();
            tasks.close();
            meters.close();
            fixture.close();
        }
    }

    static void assertDenied(Future<Object> result, Endpoint endpoint) throws Exception {
        var failure = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
        var response = assertInstanceOf(ResponseStatusException.class, failure.getCause());
        assertEquals(
                endpoint == Endpoint.USAGE ? HttpStatus.FORBIDDEN : HttpStatus.UNAUTHORIZED,
                response.getStatusCode());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void ownerWithReadScopeCanStillRevokeOwnSession(String backend) {
        try (var h = new Harness(backend)) {
            var credentials = h.credentials;
            h.store.refreshIdentity(
                    credentials.session_id(),
                    credentials.resume_token(),
                    credentials.client_stream_id(),
                    new SessionSecurity.Identity(
                            "read-tenant",
                            "alice",
                            Set.of("runs:read"),
                            Map.of(),
                            System.currentTimeMillis() + 60000));
            assertEquals(
                    Map.of("revoked", true),
                    h.request(Endpoint.REVOKE).block(Duration.ofSeconds(5)));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> h.security.identity(credentials.session_id()));
        }
    }

    @ParameterizedTest
    @MethodSource("requests")
    void authorizationAndReadHoldTheirLocksUntilCompletion(String backend, Endpoint endpoint)
            throws Exception {
        try (var h = new Harness(backend)) {
            var authorized = h.gate();
            if (endpoint == Endpoint.REVOKE) h.store.afterAuthentication = authorized;
            else h.security.afterAuthorization = authorized;
            var request = h.submit(endpoint);
            Gate.await(authorized.arrived);
            var blockStarted = new CountDownLatch(1);
            Future<?> block =
                    h.threads.submit(
                            () -> {
                                blockStarted.countDown();
                                h.block();
                            });
            Gate.await(blockStarted);
            assertThrows(
                    TimeoutException.class,
                    () -> block.get(200, TimeUnit.MILLISECONDS),
                    "revocation must wait for the authorized operation's transaction");
            h.clearObservers();
            authorized.resume.countDown();
            Object response = request.get(5, TimeUnit.SECONDS);
            assertNotNull(response);
            if (endpoint == Endpoint.SNAPSHOT)
                assertTrue(response.toString().contains("PRIVATE_AUTHORIZATION_TEST_TEXT"));
            if (endpoint == Endpoint.REVOKE) assertEquals(Map.of("revoked", true), response);
            block.get(5, TimeUnit.SECONDS);
            assertDenied(h.submit(endpoint), endpoint);
        }
    }

    @ParameterizedTest
    @MethodSource("requests")
    void requestWaitingBehindRevocationRechecksIdentityAfterTheLock(
            String backend, Endpoint endpoint) throws Exception {
        try (var h = new Harness(backend)) {
            var revokedBeforeCommit = h.gate();
            Future<?> block =
                    h.threads.submit(
                            () -> {
                                h.tx.execute(
                                        status -> {
                                            h.block();
                                            revokedBeforeCommit.pause();
                                            return null;
                                        });
                            });
            Gate.await(revokedBeforeCommit.arrived);
            // A new implementation reaches the Session lock first; an unsafe old implementation
            // reaches require first using the still-committed identity. Observe either boundary.
            var attempted = new CountDownLatch(1);
            h.store.attempted = attempted;
            h.security.attempted = attempted;
            h.governance.attempted = attempted;
            var request = h.submit(endpoint);
            Gate.await(attempted);
            assertThrows(
                    TimeoutException.class,
                    () -> request.get(200, TimeUnit.MILLISECONDS),
                    "resource access must wait for revocation to commit");
            revokedBeforeCommit.resume.countDown();
            block.get(5, TimeUnit.SECONDS);
            assertDenied(request, endpoint);
        }
    }
}
