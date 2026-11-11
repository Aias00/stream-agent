package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.ApiAccess;

import java.util.*;
import java.util.stream.Stream;

class ApiClientIdentityMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v38PreservesNativeTenantPoliciesWhileRepairingLegacyApplicationReferences(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Flyway.configure().dataSource(f.db.getDataSource()).cleanDisabled(false).load().clean();
            Flyway.configure().dataSource(f.db.getDataSource()).target("37").load().migrate();
            var policies = new LinkedHashMap<String, Map<String, Object>>();
            var keys = new LinkedHashMap<String, String>();
            for (String id : List.of("organization", "policy", "session")) {
                String tenant = "api:" + id;
                seedClient(f, id, 7, 2, 4321);
                seedPolicy(f, tenant, 50, 4, 9999, 123);
                policies.put(
                        tenant,
                        f.db.queryForMap(
                                "SELECT * FROM agent_tenant_policy WHERE tenant_id=?", tenant));
                String key = UUID.randomUUID().toString();
                keys.put(id, key);
                f.db.update(
                        "INSERT INTO"
                            + " agent_api_key(key_id,client_id,secret_hash,scopes_json,expires_at,created_at)"
                            + " VALUES(?,?,?,'[\"tasks:read\"]',9999999999999,11)",
                        key,
                        backend.equals("h2") ? id : id.toUpperCase(Locale.ROOT),
                        ApiAccess.hash(key));
                if (id.equals("organization"))
                    f.db.update(
                            "INSERT INTO"
                                + " agent_organization(tenant_id,revision,name,managed,enabled,updated_at)"
                                + " VALUES(?,1,'Legacy',1,1,0)",
                            tenant);
                else if (id.equals("policy"))
                    f.db.update(
                            "INSERT INTO"
                                + " agent_user_policy(tenant_id,user_id,revision,permissions_json,updated_at)"
                                + " VALUES(?,'alice',1,'[]',0)",
                            tenant);
                else {
                    var credentials = f.store.create("legacy-native");
                    f.db.update(
                            "UPDATE agent_session SET tenant_id=?,user_id='alice' WHERE"
                                    + " session_id=?",
                            tenant,
                            credentials.session_id());
                }
            }
            Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            policies.forEach(
                    (tenant, policy) ->
                            assertEquals(
                                    policy,
                                    f.db.queryForMap(
                                            "SELECT * FROM agent_tenant_policy WHERE tenant_id=?",
                                            tenant)));
            keys.forEach(
                    (id, key) -> {
                        assertEquals(
                                id,
                                f.db.queryForObject(
                                        "SELECT client_id FROM agent_api_key WHERE key_id=?",
                                        String.class,
                                        key));
                        assertEquals(
                                ApiAccess.hash(key),
                                f.db.queryForObject(
                                        "SELECT secret_hash FROM agent_api_key WHERE key_id=?",
                                        String.class,
                                        key));
                    });
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_organization WHERE"
                                    + " tenant_id='api:organization'",
                            Integer.class));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_user_policy WHERE tenant_id='api:policy'",
                            Integer.class));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session WHERE tenant_id='api:session' AND"
                                    + " user_id='alice'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v38RepairsLegacyReferencesAndQuotasWithoutChangingCredentialsOrUsage(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Flyway.configure().dataSource(f.db.getDataSource()).cleanDisabled(false).load().clean();
            Flyway.configure().dataSource(f.db.getDataSource()).target("37").load().migrate();
            seedClient(f, "alpha", 7, 2, 4321);
            seedPolicy(f, "api:alpha", 16, 4, 9999, 123);
            String legacyId = backend.equals("h2") ? "alpha" : "ALPHA";
            if (!backend.equals("h2")) seedPolicy(f, "api:ALPHA", 7, 2, 4321, 456);
            else {
                seedClient(f, "ALPHA", 5, 1, 1234);
                seedPolicy(f, "api:ALPHA", 5, 1, 1234, 456);
            }
            f.db.update(
                    "INSERT INTO agent_tenant_usage(tenant_id,period_key,reserved_tokens)"
                            + " VALUES('api:alpha','d:2026-10-26',77)");
            f.db.update(
                    "INSERT INTO agent_tenant_usage(tenant_id,period_key,reserved_tokens)"
                            + " VALUES('api:ALPHA','d:2026-10-26',33)");
            var credentials = f.store.create("migration-session");
            String key = UUID.randomUUID().toString(),
                    task = UUID.randomUUID().toString(),
                    lease = UUID.randomUUID().toString();
            String raw = "sa_test_" + key + "_" + "a".repeat(43), secretHash = ApiAccess.hash(raw);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_key(key_id,client_id,secret_hash,scopes_json,expires_at,created_at)"
                        + " VALUES(?,?,?,'[\"tasks:read\"]',9999999999999,11)",
                    key,
                    legacyId,
                    secretHash);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_task(task_id,client_id,key_id,idempotency_hash,request_hash,capability_id,capability_version,session_id,definition_json,business_reference_json,deadline,created_at,result_status,result_json)"
                        + " VALUES(?,?,?,?,'request','generate.text','1',?,'{}','{}',9999999999999,12,'VALIDATED','{\"answer\":\"legacy\"}')",
                    task,
                    legacyId,
                    key,
                    ApiAccess.hash("legacy"),
                    credentials.session_id());
            f.db.update(
                    "INSERT INTO agent_api_stream_lease(stream_id,gateway_id,client_id,lease_until)"
                            + " VALUES(?,?,?,9999999999999)",
                    lease,
                    UUID.randomUUID().toString(),
                    legacyId);
            f.db.update(
                    "INSERT INTO"
                        + " agent_admin_audit(audit_id,actor_id,tenant_id,user_id,action_name,details_json,created_at)"
                        + " VALUES(?,'admin','api:ALPHA','','api_client_saved','{\"revision\":2}',10)",
                    UUID.randomUUID().toString());
            long auditCount =
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_admin_audit", Long.class);
            Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            for (String table :
                    List.of("agent_api_key", "agent_api_task", "agent_api_stream_lease"))
                assertEquals(
                        "alpha",
                        f.db.queryForObject("SELECT client_id FROM " + table, String.class));
            assertEquals(
                    secretHash,
                    f.db.queryForObject(
                            "SELECT secret_hash FROM agent_api_key WHERE key_id=?",
                            String.class,
                            key));
            assertEquals(
                    "{\"answer\":\"legacy\"}",
                    f.db.queryForObject(
                            "SELECT result_json FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task));
            var policy =
                    f.db.queryForMap(
                            "SELECT"
                                + " max_active_runs,max_running_runs,max_connections,daily_tokens,monthly_tokens,last_dispatch_at"
                                + " FROM agent_tenant_policy WHERE tenant_id='api:alpha'");
            assertEquals(7, ((Number) policy.get("max_active_runs")).intValue());
            assertEquals(2, ((Number) policy.get("max_running_runs")).intValue());
            assertEquals(7, ((Number) policy.get("max_connections")).intValue());
            assertEquals(4321, ((Number) policy.get("daily_tokens")).longValue());
            assertEquals(4321L * 31, ((Number) policy.get("monthly_tokens")).longValue());
            assertEquals(123, ((Number) policy.get("last_dispatch_at")).longValue());
            assertEquals(
                    456,
                    f.db.queryForObject(
                            "SELECT last_dispatch_at FROM agent_tenant_policy WHERE"
                                    + " tenant_id='api:ALPHA'",
                            Long.class));
            assertEquals(
                    77,
                    f.db.queryForObject(
                            "SELECT reserved_tokens FROM agent_tenant_usage WHERE"
                                    + " tenant_id='api:alpha'",
                            Long.class));
            assertEquals(
                    33,
                    f.db.queryForObject(
                            "SELECT reserved_tokens FROM agent_tenant_usage WHERE"
                                    + " tenant_id='api:ALPHA'",
                            Long.class));
            assertEquals(
                    auditCount,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_admin_audit", Long.class));
            assertEquals(
                    "api:ALPHA",
                    f.db.queryForObject("SELECT tenant_id FROM agent_admin_audit", String.class));
            assertEquals(
                    "{\"revision\":2}",
                    f.db.queryForObject(
                            "SELECT details_json FROM agent_admin_audit", String.class));
            assertEquals(
                    7,
                    f.db.queryForObject(
                            "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'",
                            Integer.class));
            if (backend.equals("h2")) {
                assertEquals(
                        2,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_client", Integer.class));
                assertEquals(
                        5,
                        f.db.queryForObject(
                                "SELECT max_active_runs FROM agent_tenant_policy WHERE"
                                        + " tenant_id='api:ALPHA'",
                                Integer.class));
            }
            f.store.authenticate(
                    credentials.session_id(),
                    credentials.resume_token(),
                    credentials.client_stream_id());
        }
    }

    private static void seedClient(
            DurableStoreTest.Fixture f, String id, int pending, int running, long daily) {
        f.db.update(
                "INSERT INTO"
                    + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,rate_count,created_at,updated_at)"
                    + " VALUES(?,?,'test',TRUE,2,'[]','[\"tasks:read\"]',?,?,1000,?,120,7,10,10)",
                id,
                id,
                pending,
                running,
                daily);
    }

    private static void seedPolicy(
            DurableStoreTest.Fixture f,
            String tenant,
            int pending,
            int running,
            long daily,
            long dispatch) {
        f.db.update(
                "INSERT INTO"
                    + " agent_tenant_policy(tenant_id,max_active_runs,daily_tokens,monthly_tokens,updated_at,max_connections,max_running_runs,last_dispatch_at)"
                    + " VALUES(?,?,?,?,10,?,?,?)",
                tenant,
                pending,
                daily,
                daily * 31,
                pending,
                running,
                dispatch);
    }
}
