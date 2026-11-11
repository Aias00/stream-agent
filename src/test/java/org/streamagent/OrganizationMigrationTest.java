package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.Set;
import java.util.stream.Stream;

class OrganizationMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v14UpgradePreservesExistingIdentitiesQuotasAndActiveTasksUntilOrganizationEnrollment(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Flyway.configure().dataSource(f.db.getDataSource()).cleanDisabled(false).load().clean();
            Flyway.configure().dataSource(f.db.getDataSource()).target("14").load().migrate();
            f.legacyOutput(true);
            var c = f.store.create("legacy_before_v15");
            var s = new UserAccessPolicyTest.Setup(f);
            s.policy.update(
                    "legacy",
                    "alice",
                    UserAccessPolicyTest.FULL,
                    Set.of("default"),
                    0,
                    "test-admin");
            var legacy = s.json.valueToTree(s.identity("legacy", "alice"));
            ((com.fasterxml.jackson.databind.node.ObjectNode) legacy).remove("loginSession");
            long at = f.store.now();
            f.db.update(
                    "UPDATE agent_session SET"
                        + " tenant_id='legacy',user_id='alice',identity_json=?,identity_expires_at=?,client_seq=1,connection_epoch=1,connection_lease_until=?"
                        + " WHERE session_id=?",
                    s.json.valueToTree(legacy).toString(),
                    legacy.path("expiresAt").asLong(),
                    at + 30000,
                    c.session_id());
            String id = java.util.UUID.randomUUID().toString();
            f.db.update(
                    "INSERT INTO"
                        + " agent_run(run_id,session_id,command_id,status,input_text,output_text,execution_epoch,owner_id,lease_until,created_at,updated_at)"
                        + " VALUES(?,?,?,'RUNNING','preserve existing task','',1,'worker',?,?,?)",
                    id,
                    c.session_id(),
                    java.util.UUID.randomUUID().toString(),
                    at + 30000,
                    at,
                    at);
            var binding = new DurableStore.Binding(c.session_id(), 1, 2, 0, 0);
            var run = f.store.run(id);
            var identity =
                    f.db.queryForMap(
                            "SELECT"
                                + " token_hash,identity_json,client_seq,connection_epoch,connection_lease_until"
                                + " FROM agent_session WHERE session_id=?",
                            c.session_id());
            var quota =
                    f.db.queryForMap("SELECT * FROM agent_tenant_policy WHERE tenant_id='legacy'");
            Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            f.legacyOutput(false);
            var organization = new OrganizationAccess(f.db, s.json, s.governance, f.store, s.audit);
            var beans = new StaticListableBeanFactory();
            beans.addBean("organization", organization);
            ReflectionTestUtils.setField(
                    s.security, "organizations", beans.getBeanProvider(OrganizationAccess.class));
            assertEquals(
                    identity,
                    f.db.queryForMap(
                            "SELECT"
                                + " token_hash,identity_json,client_seq,connection_epoch,connection_lease_until"
                                + " FROM agent_session WHERE session_id=?",
                            c.session_id()));
            var upgradedQuota =
                    f.db.queryForMap("SELECT * FROM agent_tenant_policy WHERE tenant_id='legacy'");
            assertEquals(0L, upgradedQuota.remove("login_epoch"));
            assertEquals(0L, upgradedQuota.remove("auth_epoch"));
            assertEquals(0L, upgradedQuota.remove("scim_mutation_window"));
            assertEquals(0, upgradedQuota.remove("scim_mutation_attempts"));
            assertEquals(quota, upgradedQuota);
            assertEquals(run, f.store.run(run.id()));
            assertTrue(f.store.active(run));
            assertTrue(f.store.owns(binding));
            assertEquals(
                    UserAccessPolicyTest.FULL, s.security.identity(c.session_id()).permissions());
            assertEquals(0, organization.organization("legacy").revision());
            assertFalse(organization.organization("legacy").managed());
            assertTrue(organization.roles("legacy").isEmpty());
            assertTrue(
                    ((java.util.List<?>) organization.members("legacy", "", 50).get("items"))
                            .isEmpty());
        }
    }
}
