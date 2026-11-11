package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.concurrent.*;

class ApplicationDelegationsTest {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;
    private static final Set<String> SCOPES = Set.of("tasks:create", "tasks:respond");
    private static final Set<String> RESOURCES = Set.of("household:FamilyA");

    static class Fixture extends ExecutionTasksTest.Fixture {
        final ConnectionCatalog connectors;
        final ManagedConnections connections;
        final ApplicationDelegations delegations;

        Fixture() throws Exception {
            publish(single("1"));
            var governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            var audit = new AdminAudit(base.db, JSON);
            connectors =
                    new ConnectionCatalog(
                            List.of(
                                    new ConnectionCatalog.Connector(
                                            "food",
                                            "https://food.invalid/api",
                                            Map.of("service", "FOOD_TOKEN"),
                                            Set.of("menus:read"))),
                            new MockEnvironment().withProperty("FOOD_TOKEN", "SECRET_SENTINEL"));
            connections = new ManagedConnections(base.db, access, governance, audit, connectors);
            delegations =
                    new ApplicationDelegations(base.db, access, governance, audit, connections);
        }

        ApplicationDelegations.Policy enable(boolean connection) {
            if (connection)
                connections.save(
                        new ManagedConnections.Connection(
                                "alpha",
                                "food-main",
                                "Food",
                                true,
                                0,
                                "food",
                                "service",
                                Set.of("menus:read"),
                                RESOURCES),
                        "admin");
            return delegations.savePolicy(
                    new ApplicationDelegations.Policy(
                            "alpha",
                            true,
                            0,
                            3600,
                            Set.of("answer@1"),
                            SCOPES,
                            connection ? Set.of("food-main") : Set.of(),
                            RESOURCES),
                    "admin");
        }

        ApplicationDelegations.IssueRequest request(boolean connection) {
            return new ApplicationDelegations.IssueRequest(
                    "user:Alice",
                    Set.of("answer@1"),
                    SCOPES,
                    RESOURCES,
                    connection ? Set.of("food-main") : Set.of(),
                    base.store.now() + 600000);
        }

        String issue(boolean connection) {
            return (String)
                    delegations
                            .issue(caller, UUID.randomUUID().toString(), request(connection))
                            .get("id");
        }

        ApplicationDelegations.Snapshot active(String id) {
            return delegations.requireActive("alpha", id, "answer", "1", "tasks:create");
        }
    }

    @Test
    void disabledByDefaultAndEveryAuthorityIsAnIntersection() throws Exception {
        try (var f = new Fixture()) {
            assertFalse(f.delegations.policy("alpha").enabled());
            assertEquals(0, f.delegations.policy("alpha").revision());
            assertEquals(
                    "DELEGATION_DISABLED",
                    assertThrows(ApiProblem.class, () -> f.issue(false)).code);
            f.enable(false);
            var unauthorized =
                    new ApplicationDelegations.IssueRequest(
                            "user:Alice",
                            Set.of("answer@1"),
                            SCOPES,
                            Set.of("household:Other"),
                            Set.of(),
                            f.base.store.now() + 600000);
            assertEquals(
                    "DELEGATION_POLICY_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.delegations.issue(f.caller, "forged", unauthorized))
                            .code);
            var caller =
                    f.access.authenticate(
                            f.access
                                    .issue(
                                            "alpha",
                                            new ApiAccess.KeyRequest(
                                                    Set.of("delegations:create", "tasks:create"),
                                                    System.currentTimeMillis() + 60000),
                                            "admin")
                                    .apiKey(),
                            "delegations:create");
            assertEquals(
                    "SCOPE_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.delegations.issue(caller, "scope", f.request(false)))
                            .code);
            assertEquals(0, f.count("agent_application_delegation"));
        }
    }

    @Test
    void referenceIsAppOwnedAndSubjectAndResourcesStayCaseSensitive() throws Exception {
        try (var f = new Fixture()) {
            f.enable(false);
            String id = f.issue(false);
            assertEquals("user:Alice", f.active(id).subject());
            assertEquals(RESOURCES, f.active(id).resources());
            f.client("beta");
            var beta = f.access.authenticate(f.key("beta").apiKey(), "delegations:read");
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.delegations.view(beta, id)).status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.delegations.revoke(beta, id)).status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.delegations.requireActive("beta", id, "tasks:create"))
                            .status);
            var changed =
                    new ApplicationDelegations.IssueRequest(
                            "user:alice",
                            Set.of("answer@1"),
                            SCOPES,
                            RESOURCES,
                            Set.of(),
                            f.base.store.now() + 600000);
            String other =
                    (String) f.delegations.issue(f.caller, "different-user", changed).get("id");
            assertFalse(ApplicationDelegations.sameSubjectAuthority(f.active(id), f.active(other)));
            assertEquals(
                    "DELEGATION_CAPABILITY_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.delegations.requireActive(
                                                    "alpha", id, "Answer", "1", "tasks:create"))
                            .code);
        }
    }

    @Test
    void concurrentCanonicalIssuanceHasOneImmutableReceiptAndSurvivesKeyRotation()
            throws Exception {
        try (var f = new Fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            f.enable(false);
            var request = f.request(false);
            var futures = new ArrayList<Future<Map<String, Object>>>();
            for (int i = 0; i < 6; i++)
                futures.add(
                        executor.submit(
                                () -> f.delegations.issue(f.caller, "same-command", request)));
            var ids = new HashSet<String>();
            Map<String, Object> first = null;
            for (var future : futures) {
                var receipt = future.get(10, TimeUnit.SECONDS);
                ids.add((String) receipt.get("id"));
                if (first == null) first = receipt;
                else
                    assertEquals(
                            JSON.readTree(JSON.writeValueAsString(first)),
                            JSON.readTree(JSON.writeValueAsString(receipt)));
            }
            assertEquals(1, ids.size());
            assertEquals(1, f.count("agent_application_delegation"));
            String id = ids.iterator().next();
            f.access.revoke("alpha", f.credential.credential().id(), "admin");
            assertEquals(id, f.active(id).id());
            var fresh = f.access.authenticate(f.key("alpha").apiKey(), "delegations:read");
            assertEquals(id, f.delegations.view(fresh, id).id());
            assertEquals(id, f.delegations.issue(fresh, "same-command", request).get("id"));
            var changed =
                    new ApplicationDelegations.IssueRequest(
                            "user:Bob",
                            request.capabilities(),
                            request.scopes(),
                            request.resources(),
                            request.connectionIds(),
                            request.expiresAt());
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.delegations.issue(fresh, "same-command", changed))
                            .code);
        }
    }

    @Test
    void revokeAndPolicyChangeDoNotRewriteAcceptedReceiptsOrReviveOldGrants() throws Exception {
        try (var f = new Fixture()) {
            var policy = f.enable(false);
            var request = f.request(false);
            var receipt = f.delegations.issue(f.caller, "original", request);
            String id = (String) receipt.get("id");
            assertTrue(f.delegations.revoke(f.caller, id).revoked());
            assertTrue(f.delegations.revoke(f.caller, id).revoked());
            assertEquals(
                    "DELEGATION_REVOKED", assertThrows(ApiProblem.class, () -> f.active(id)).code);
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='application_delegation_revoked'",
                            Integer.class));
            assertEquals(
                    JSON.readTree(JSON.writeValueAsString(receipt)),
                    JSON.readTree(
                            JSON.writeValueAsString(
                                    f.delegations.issue(f.caller, "original", request))));
            String next = f.issue(false);
            f.delegations.savePolicy(
                    new ApplicationDelegations.Policy(
                            "alpha",
                            true,
                            policy.revision(),
                            1800,
                            policy.capabilities(),
                            policy.scopes(),
                            policy.connectionIds(),
                            policy.resources()),
                    "admin");
            assertEquals(
                    "DELEGATION_REVOKED",
                    assertThrows(ApiProblem.class, () -> f.active(next)).code);
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(ApiProblem.class, () -> f.delegations.savePolicy(policy, "admin"))
                            .code);
        }
    }

    @Test
    void expiryAndCurrentV3GrantRevocationAreRechecked() throws Exception {
        try (var f = new Fixture()) {
            f.enable(false);
            long now = f.base.store.now();
            for (long expiry : List.of(now - 1, now + 3601000)) {
                var request =
                        new ApplicationDelegations.IssueRequest(
                                "user:Alice",
                                Set.of("answer@1"),
                                SCOPES,
                                RESOURCES,
                                Set.of(),
                                expiry);
                assertEquals(
                        "DELEGATION_EXPIRY_INVALID",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.delegations.issue(
                                                        f.caller,
                                                        UUID.randomUUID().toString(),
                                                        request))
                                .code);
            }
            String id = f.issue(false);
            var old = f.active(id);
            var expired =
                    new ApplicationDelegations.Snapshot(
                            old.id(),
                            old.clientId(),
                            old.subject(),
                            old.capabilities(),
                            old.scopes(),
                            old.resources(),
                            old.connections(),
                            old.policyRevision(),
                            1,
                            false,
                            old.createdAt());
            f.base.db.update(
                    "UPDATE agent_application_delegation SET definition_json=?,expires_at=1 WHERE"
                            + " delegation_id=?",
                    f.access.encode(expired),
                    id);
            assertEquals(
                    "DELEGATION_REVOKED", assertThrows(ApiProblem.class, () -> f.active(id)).code);
            String second = f.issue(false);
            f.revokeTop();
            assertEquals(
                    "DELEGATION_CAPABILITY_DENIED",
                    assertThrows(ApiProblem.class, () -> f.active(second)).code);
        }
    }

    @Test
    void managedConnectionRevisionIsFrozenAndSecretNeverEntersGrantOrAudit() throws Exception {
        try (var f = new Fixture()) {
            f.enable(true);
            String id = f.issue(true);
            assertEquals(Map.of("food-main", 1L), f.active(id).connections());
            assertEquals(
                    "SECRET_SENTINEL",
                    f.connectors.credential("food", "service", Set.of("menus:read")));
            assertFalse(f.access.encode(f.connections.list("alpha")).contains("SECRET_SENTINEL"));
            assertFalse(f.access.encode(f.active(id)).contains("SECRET_SENTINEL"));
            assertFalse(
                    f.base.db
                            .queryForList(
                                    "SELECT details_json FROM agent_admin_audit", String.class)
                            .toString()
                            .contains("SECRET_SENTINEL"));
            var current = f.connections.get("alpha", "food-main");
            f.connections.save(
                    new ManagedConnections.Connection(
                            "alpha",
                            current.id(),
                            "Renamed",
                            true,
                            current.revision(),
                            current.connectorRef(),
                            current.credentialRef(),
                            current.operations(),
                            current.resources()),
                    "admin");
            assertEquals(
                    "CONNECTION_REVOKED", assertThrows(ApiProblem.class, () -> f.active(id)).code);
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(ApiProblem.class, () -> f.connections.save(current, "admin"))
                            .code);
        }
    }

    @Test
    void connectorPolicyCannotBeOverriddenByManagementAndCanAlwaysBeDisabled() throws Exception {
        try (var f = new Fixture()) {
            assertEquals(
                    "CONNECTION_CATALOG_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.connections.save(
                                                    new ManagedConnections.Connection(
                                                            "alpha",
                                                            "bad",
                                                            "Bad",
                                                            true,
                                                            0,
                                                            "food",
                                                            "other-secret",
                                                            Set.of("menus:read"),
                                                            RESOURCES),
                                                    "admin"))
                            .code);
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.connections.save(
                                    new ManagedConnections.Connection(
                                            "alpha",
                                            "bad",
                                            "Bad",
                                            true,
                                            0,
                                            "food",
                                            "service",
                                            Set.of("menus:write"),
                                            RESOURCES),
                                    "admin"));
            f.enable(true);
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            var empty =
                    new ManagedConnections(
                            f.base.db,
                            f.access,
                            governance,
                            new AdminAudit(f.base.db, JSON),
                            new ConnectionCatalog(List.of(), new MockEnvironment()));
            var value = f.connections.get("alpha", "food-main");
            assertFalse(
                    empty.save(
                                    new ManagedConnections.Connection(
                                            "alpha",
                                            value.id(),
                                            value.name(),
                                            false,
                                            value.revision(),
                                            value.connectorRef(),
                                            value.credentialRef(),
                                            value.operations(),
                                            value.resources()),
                                    "admin")
                            .enabled());
        }
    }

    @Test
    void missingOrRotatedDeploymentCredentialDoesNotChangeFrozenAuthority() throws Exception {
        var env = new MockEnvironment().withProperty("FOOD_TOKEN", "first");
        var catalog =
                new ConnectionCatalog(
                        List.of(
                                new ConnectionCatalog.Connector(
                                        "food",
                                        "https://food.invalid",
                                        Map.of("service", "FOOD_TOKEN"),
                                        Set.of("menus:read"))),
                        env);
        assertEquals("first", catalog.credential("food", "service", Set.of("menus:read")));
        env.setProperty("FOOD_TOKEN", "second");
        assertEquals("second", catalog.credential("food", "service", Set.of("menus:read")));
        env.setProperty("FOOD_TOKEN", "");
        assertEquals(
                "CONNECTION_CREDENTIAL_UNAVAILABLE",
                assertThrows(
                                ApiProblem.class,
                                () -> catalog.credential("food", "service", Set.of("menus:read")))
                        .code);
        assertEquals(
                Set.of("id", "credentialRefs", "operations"),
                catalog.publicCatalog().getFirst().keySet());
    }

    @Test
    void deploymentDestinationAndCredentialLocationDriftInvalidateExistingConnectionUntilResaved()
            throws Exception {
        try (var f = new Fixture()) {
            f.enable(true);
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            var original = f.connections.get("alpha", "food-main");
            for (var connector :
                    List.of(
                            new ConnectionCatalog.Connector(
                                    "food",
                                    "https://other.invalid/api",
                                    Map.of("service", "FOOD_TOKEN"),
                                    Set.of("menus:read")),
                            new ConnectionCatalog.Connector(
                                    "food",
                                    "https://food.invalid/api",
                                    Map.of("service", "OTHER_TOKEN"),
                                    Set.of("menus:read")))) {
                var changed =
                        new ManagedConnections(
                                f.base.db,
                                f.access,
                                governance,
                                new AdminAudit(f.base.db, JSON),
                                new ConnectionCatalog(List.of(connector), new MockEnvironment()));
                assertEquals(
                        "CONNECTION_CATALOG_CHANGED",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                changed.requireActive(
                                                        "alpha", "food-main", original.revision()))
                                .code);
            }
            var changed =
                    new ManagedConnections(
                            f.base.db,
                            f.access,
                            governance,
                            new AdminAudit(f.base.db, JSON),
                            new ConnectionCatalog(
                                    List.of(
                                            new ConnectionCatalog.Connector(
                                                    "food",
                                                    "https://other.invalid/api",
                                                    Map.of("service", "FOOD_TOKEN"),
                                                    Set.of("menus:read"))),
                                    new MockEnvironment()));
            var saved = changed.save(original, "admin");
            assertEquals(saved, changed.requireActive("alpha", "food-main", saved.revision()));
            assertEquals(
                    "CONNECTION_REVOKED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            changed.requireActive(
                                                    "alpha", "food-main", original.revision()))
                            .code);
        }
    }

    @Test
    void deploymentCatalogRejectsDuplicateFieldsTrailingDocumentsAndExcessiveDepth()
            throws Exception {
        var path = java.nio.file.Files.createTempFile("stream-agent-connector-test-", ".json");
        try {
            for (String text :
                    List.of(
                            "{\"connectors\":[],\"connectors\":[]}",
                            "{\"connectors\":[]} {}",
                            "{\"connectors\":" + "[".repeat(20) + "]".repeat(20) + "}")) {
                java.nio.file.Files.writeString(path, text);
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                new ConnectionCatalog(
                                        JSON,
                                        new MockEnvironment()
                                                .withProperty(
                                                        "agent.api.connection-catalog",
                                                        path.toString())));
            }
        } finally {
            java.nio.file.Files.deleteIfExists(path);
        }
    }

    @Test
    void transactionRollbackLeavesNoGrantOrAuditAndNoSecretTableExists() throws Exception {
        try (var f = new Fixture()) {
            f.enable(false);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            tx.execute(
                                    status -> {
                                        f.issue(false);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(0, f.count("agent_application_delegation"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='application_delegation_issued'",
                            Integer.class));
        }
    }

    @Test
    void resourceWildcardsAndUnboundedOrNonCanonicalIdentifiersAreRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ApplicationDelegations.IssueRequest(
                                "user",
                                Set.of("answer@1"),
                                Set.of("tasks:respond"),
                                Set.of(),
                                Set.of(),
                                1));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ApplicationDelegations.Policy(
                                "alpha",
                                true,
                                0,
                                300,
                                Set.of("answer@1"),
                                Set.of("tasks:respond"),
                                Set.of(),
                                Set.of()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ApplicationDelegations.IssueRequest(
                                "user",
                                Set.of("answer@1"),
                                SCOPES,
                                Set.of("household:*"),
                                Set.of(),
                                1));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ApplicationDelegations.IssueRequest(
                                "用户", Set.of("answer@1"), SCOPES, Set.of(), Set.of(), 1));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ManagedConnections.Connection(
                                "alpha",
                                "Food",
                                "Food",
                                true,
                                0,
                                "food",
                                "service",
                                Set.of("menus:read"),
                                Set.of()));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ConnectionCatalog.Connector(
                                "food",
                                "https://secret@food.invalid",
                                Map.of("service", "FOOD_TOKEN"),
                                Set.of("menus:read")));
    }
}
