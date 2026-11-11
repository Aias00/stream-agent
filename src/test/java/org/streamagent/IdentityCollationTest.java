package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

class IdentityCollationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static SessionSecurity.Identity identity(String tenant, String user) {
        return new SessionSecurity.Identity(
                tenant,
                user,
                Set.of("runs:read", "runs:execute"),
                Map.of(),
                System.currentTimeMillis() + 60000);
    }

    private static SessionSecurity enable(DurableStoreTest.Fixture f, TenantGovernance governance) {
        ReflectionTestUtils.setField(governance, "store", f.store);
        var security =
                new SessionSecurity(
                        f.db,
                        new ObjectMapper(),
                        true,
                        SessionSecurityTest.SECRET,
                        "test-issuer",
                        "test-app");
        ReflectionTestUtils.setField(f.store, "security", security);
        ReflectionTestUtils.setField(f.store, "governance", governance);
        return security;
    }

    private static DurableStore.Binding attach(
            DurableStore store, DurableStore.Credentials credentials) {
        return store.attach(
                credentials.session_id(),
                credentials.resume_token(),
                credentials.client_stream_id(),
                0);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tenantCaseSeparatesPoliciesUsageAdmissionAndBlocking(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var tx =
                    new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            var governance = new TenantGovernance(f.db, tx, true, 1, 100, 200);
            var security = enable(f, governance);
            var upper = f.store.create("upper_tenant", identity("Tenant-A", "alice"));
            var lower = f.store.create("lower_tenant", identity("tenant-a", "alice"));
            assertEquals(
                    2,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_tenant_policy", Integer.class));

            governance.session(
                    upper.session_id(),
                    () -> {
                        governance.reserve(upper.session_id(), 100, 1704067200000L);
                        return null;
                    });
            governance.session(
                    lower.session_id(),
                    () -> {
                        governance.reserve(lower.session_id(), 100, 1704067200000L);
                        return null;
                    });
            assertThrows(
                    TenantGovernance.Limited.class,
                    () ->
                            governance.session(
                                    upper.session_id(),
                                    () -> {
                                        governance.reserve(upper.session_id(), 1, 1704067200000L);
                                        return null;
                                    }));
            assertEquals(
                    4,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_tenant_usage", Integer.class));

            var upperBinding = attach(f.store, upper);
            var lowerBinding = attach(f.store, lower);
            var upperRun =
                    f.store.accept(upperBinding, DurableStoreTest.command(1, "upper tenant run"));
            var lowerRun =
                    f.store.accept(lowerBinding, DurableStoreTest.command(1, "lower tenant run"));
            governance.update("Tenant-A", new TenantGovernance.Policy(2, 150, 300));
            assertEquals(1, governance.policy("tenant-a").maxActiveRuns());
            assertEquals(100, governance.policy("tenant-a").dailyTokens());

            governance.block("Tenant-A", "", true);
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> security.identity(upper.session_id()));
            assertFalse(f.store.owns(upperBinding));
            assertEquals("CANCELLED", f.store.run(upperRun.runId()).status());
            assertEquals("tenant-a", security.identity(lower.session_id()).tenant());
            assertTrue(f.store.owns(lowerBinding));
            assertEquals("CREATED", f.store.run(lowerRun.runId()).status());
            assertNotNull(f.store.create("lower_after_block", identity("tenant-a", "alice")));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void userCaseSeparatesBlockTargetsWithinOneTenant(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var tx =
                    new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            var governance = new TenantGovernance(f.db, tx, true, 4, 1000, 2000);
            var security = enable(f, governance);
            var upper = f.store.create("upper_user", identity("tenant-a", "Alice"));
            var lower = f.store.create("lower_user", identity("tenant-a", "alice"));
            var upperBinding = attach(f.store, upper);
            var lowerBinding = attach(f.store, lower);
            var upperRun =
                    f.store.accept(upperBinding, DurableStoreTest.command(1, "upper user run"));
            var lowerRun =
                    f.store.accept(lowerBinding, DurableStoreTest.command(1, "lower user run"));

            governance.block("tenant-a", "Alice", true);
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> security.identity(upper.session_id()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.store.create("blocked_upper_user", identity("tenant-a", "Alice")));
            assertEquals("CANCELLED", f.store.run(upperRun.runId()).status());
            assertEquals("alice", security.identity(lower.session_id()).user());
            assertTrue(f.store.owns(lowerBinding));
            assertEquals("CREATED", f.store.run(lowerRun.runId()).status());
            assertNotNull(f.store.create("lower_user_after_block", identity("tenant-a", "alice")));

            governance.block("tenant-a", "alice", true);
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_identity_block WHERE tenant_id='tenant-a'",
                            Integer.class));
            governance.block("tenant-a", "Alice", false);
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.store.create("lower_still_blocked", identity("tenant-a", "alice")));
            assertNotNull(f.store.create("upper_unblocked", identity("tenant-a", "Alice")));
        }
    }
}
