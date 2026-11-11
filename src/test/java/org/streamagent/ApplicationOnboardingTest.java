package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;

import java.util.*;

class ApplicationOnboardingTest {
    @Test
    void previewHasNoWritesAndProvisionIsAtomicMinimalAndIdempotent() throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            f.definitions.register(f.single("answer"), "test");
            var service =
                    new ApplicationOnboarding(
                            f.base.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.base.db.getDataSource())),
                            f.access,
                            f.definitions,
                            ExecutionDefinitionsTest.JSON);
            var request =
                    new ApplicationOnboarding.Request(
                            "new-business",
                            "New Business",
                            "development",
                            "answer",
                            "1",
                            ExecutionDefinitionsTest.JSON.readTree("{\"text\":\"fixture\"}"),
                            null);
            var before =
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_client", Integer.class);
            service.preview(request);
            assertEquals(
                    before,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_client", Integer.class));
            var result = service.provision(request, "test");
            assertEquals(false, result.get("replayed"));
            var client = f.access.client("new-business");
            assertEquals(Set.of("generate.text@1"), client.grants());
            assertEquals(ApplicationOnboarding.SCOPES, client.scopes());
            assertEquals(Set.of("answer@1"), f.definitions.grants(client.id()).grants());
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_key WHERE client_id=?",
                            Integer.class,
                            client.id()));
            assertEquals(true, service.provision(request, "test").get("replayed"));
            assertEquals(client, f.access.client(client.id()));
            assertEquals(
                    "ONBOARDING_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            service.provision(
                                                    new ApplicationOnboarding.Request(
                                                            "new-business",
                                                            "Changed",
                                                            "development",
                                                            "answer",
                                                            "1",
                                                            request.input(),
                                                            null),
                                                    "test"))
                            .code);
            assertEquals(
                    "ONBOARDING_CLIENT_EXISTS",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            service.provision(
                                                    new ApplicationOnboarding.Request(
                                                            "alpha",
                                                            "Existing",
                                                            "development",
                                                            "answer",
                                                            "1",
                                                            request.input(),
                                                            null),
                                                    "test"))
                            .code);
            assertEquals(
                    0, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }

    @Test
    void invalidInputsDisabledDependenciesAndChangedAuthorityAreRejectedWithoutPartialApplications()
            throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            f.definitions.register(f.single("answer"), "test");
            var service =
                    new ApplicationOnboarding(
                            f.base.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.base.db.getDataSource())),
                            f.access,
                            f.definitions,
                            ExecutionDefinitionsTest.JSON);
            var invalid =
                    new ApplicationOnboarding.Request(
                            "reject-me",
                            "Rejected",
                            "development",
                            "answer",
                            "1",
                            ExecutionDefinitionsTest.JSON.createObjectNode(),
                            null);
            assertEquals(
                    "ONBOARDING_INPUT_INVALID",
                    assertThrows(ApiProblem.class, () -> service.provision(invalid, "test")).code);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_client WHERE client_id='reject-me'",
                            Integer.class));
            var good =
                    new ApplicationOnboarding.Request(
                            "reject-me",
                            "Business",
                            "development",
                            "answer",
                            "1",
                            ExecutionDefinitionsTest.JSON.readTree("{\"text\":\"fixture\"}"),
                            null);
            f.base.db.update(
                    "UPDATE agent_api_capability SET enabled=FALSE WHERE"
                            + " capability_id='generate.text'");
            assertThrows(ApiProblem.class, () -> service.provision(good, "test"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_client WHERE client_id='reject-me'",
                            Integer.class));
            f.base.db.update(
                    "UPDATE agent_api_capability SET enabled=TRUE WHERE"
                            + " capability_id='generate.text'");
            service.provision(good, "test");
            var grants = f.definitions.grants("reject-me");
            f.definitions.saveGrants("reject-me", grants.revision(), Set.of(), "test");
            assertEquals(
                    "ONBOARDING_APPLICATION_CHANGED",
                    assertThrows(ApiProblem.class, () -> service.provision(good, "test")).code);
            assertTrue(f.definitions.grants("reject-me").grants().isEmpty());
        }
    }

    @Test
    void failedGrantCommitRollsBackTheApplicationAndTenantReservation() throws Exception {
        try (var f = new ExecutionDefinitionsTest.Fixture("h2")) {
            f.definitions.register(f.single("answer"), "test");
            var definitions = org.mockito.Mockito.spy(f.definitions);
            org.mockito.Mockito.doThrow(new ApiProblem(409, "fixture_grant_failure"))
                    .when(definitions)
                    .saveGrants(
                            org.mockito.ArgumentMatchers.eq("rollback-business"),
                            org.mockito.ArgumentMatchers.eq(0L),
                            org.mockito.ArgumentMatchers.anySet(),
                            org.mockito.ArgumentMatchers.anyString());
            var service =
                    new ApplicationOnboarding(
                            f.base.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.base.db.getDataSource())),
                            f.access,
                            definitions,
                            ExecutionDefinitionsTest.JSON);
            var request =
                    new ApplicationOnboarding.Request(
                            "rollback-business",
                            "Rollback",
                            "development",
                            "answer",
                            "1",
                            ExecutionDefinitionsTest.JSON.readTree("{\"text\":\"fixture\"}"),
                            null);
            assertThrows(ApiProblem.class, () -> service.provision(request, "test"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_client WHERE"
                                    + " client_id='rollback-business'",
                            Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_application_onboarding WHERE"
                                    + " client_id='rollback-business'",
                            Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tenant_policy WHERE"
                                    + " tenant_id='api:rollback-business'",
                            Integer.class));
        }
    }
}
