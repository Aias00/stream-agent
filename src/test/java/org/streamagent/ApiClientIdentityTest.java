package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.*;

import java.util.stream.Stream;

class ApiClientIdentityTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void clientWritesAndTaskAdmissionUseTheStoredIdentity(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var original = f.client("alpha");
            String lookup = backend.equals("h2") ? "alpha" : "ALPHA";
            var saved =
                    f.access.save(
                            new ApiAccess.Client(
                                    lookup,
                                    "updated",
                                    original.environment(),
                                    true,
                                    original.revision(),
                                    original.grants(),
                                    original.scopes(),
                                    3,
                                    1,
                                    1000,
                                    123456,
                                    120),
                            "admin");
            assertEquals("alpha", saved.id());
            var policy =
                    f.base.db.queryForMap(
                            "SELECT max_active_runs,max_running_runs,daily_tokens,monthly_tokens"
                                    + " FROM agent_tenant_policy WHERE tenant_id='api:alpha'");
            assertEquals(3, ((Number) policy.get("max_active_runs")).intValue());
            assertEquals(1, ((Number) policy.get("max_running_runs")).intValue());
            assertEquals(123456, ((Number) policy.get("daily_tokens")).longValue());
            assertEquals(123456L * 31, ((Number) policy.get("monthly_tokens")).longValue());
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tenant_policy WHERE tenant_id='api:ALPHA'",
                            Integer.class));
            var key = f.key(lookup);
            assertEquals("alpha", key.credential().clientId());
            assertEquals(
                    "alpha",
                    f.base.db.queryForObject(
                            "SELECT client_id FROM agent_api_key WHERE key_id=?",
                            String.class,
                            key.credential().id()));
            var principal = f.access.authenticate(key.apiKey(), "tasks:create");
            assertEquals("alpha", principal.clientId());
            var task = f.tasks.submit(principal, "stored-id", f.request());
            assertEquals(
                    "alpha",
                    f.base.db.queryForObject(
                            "SELECT client_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id")));
            assertEquals(
                    "api:alpha",
                    f.base.db.queryForObject(
                            "SELECT s.tenant_id FROM agent_session s JOIN agent_api_task t ON"
                                    + " t.session_id=s.session_id WHERE t.task_id=?",
                            String.class,
                            task.get("id")));
            f.access.revoke(lookup, key.credential().id(), "admin");
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.access.authenticate(key.apiKey(), "tasks:read"))
                            .status);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tenant_policy WHERE tenant_id='api:ALPHA'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void oldCredentialsResolveToTheParentIdentity(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            f.client("alpha");
            var key = f.key("alpha");
            // MySQL accepted these aliases before the fix. H2 keeps exact IDs.
            String legacyId = backend.equals("h2") ? "alpha" : "ALPHA";
            f.base.db.update(
                    "UPDATE agent_api_key SET client_id=? WHERE key_id=?",
                    legacyId,
                    key.credential().id());
            var principal = f.access.authenticate(key.apiKey(), "tasks:create");
            assertEquals("alpha", principal.clientId());
            assertEquals(key.credential().id(), principal.keyId());
            assertNotNull(f.tasks.submit(principal, "old-key", f.request()).get("id"));
        }
    }

    @Test
    void caseSensitiveDatabasesKeepExistingApplicationsDistinct() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            f.client("ALPHA");
            var lower = f.key("alpha");
            var upper = f.key("ALPHA");
            assertEquals("alpha", f.access.authenticate(lower.apiKey(), "tasks:create").clientId());
            assertEquals("ALPHA", f.access.authenticate(upper.apiKey(), "tasks:create").clientId());
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_client", Integer.class));
            f.access.revoke("ALPHA", upper.credential().id(), "admin");
            assertNotNull(f.access.authenticate(lower.apiKey(), "tasks:read"));
        }
    }
}
