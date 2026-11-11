package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/** Authenticated gateways, runtime, and workers exercise shared authorization in separate JVMs. */
class AuthenticatedDeploymentTest {
    static final String SCOPES =
            "runs:read runs:execute runs:cancel knowledge:read knowledge:write tenant:usage";

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static String[] settings() {
        return new String[] {
            "--agent.models.mode=fake",
            "--agent.auth.enabled=true",
            "--agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "--agent.auth.issuer=test-issuer",
            "--agent.auth.audience=test-app",
            "--agent.admin.key=authenticated-cluster-admin",
            "--agent.tenant.max-active-runs=1"
        };
    }

    static HttpResponse<String> request(
            int port, String method, String path, Map<String, String> headers, String body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json");
        headers.forEach(builder::header);
        return HttpClient.newHttpClient()
                .send(
                        builder.method(
                                        method,
                                        body == null
                                                ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofString(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }

    static String jwt(String tenant, String user, String scopes) throws Exception {
        return SessionSecurityTest.token(
                tenant,
                user,
                scopes,
                "test-issuer",
                "test-app",
                System.currentTimeMillis() + 600000);
    }

    static HttpResponse<String> createResponse(int port, String authorization) throws Exception {
        return request(
                port,
                "POST",
                "/api/sessions",
                authorization == null ? Map.of() : Map.of("Authorization", authorization),
                WirePeer.JSON.writeValueAsString(
                        Map.of("client_stream_id", UUID.randomUUID().toString())));
    }

    static JsonNode create(int port, String tenant, String user, String scopes) throws Exception {
        String caller = jwt(tenant, user, scopes);
        var response = createResponse(port, caller);
        assertEquals(200, response.statusCode(), response.body());
        return ((com.fasterxml.jackson.databind.node.ObjectNode)
                        WirePeer.JSON.readTree(response.body()))
                .put("identity_token", caller);
    }

    static Map<String, String> capability(JsonNode credentials) {
        return Map.of(
                "Authorization",
                "Bearer " + credentials.path("resume_token").asText(),
                "X-Client-Stream",
                credentials.path("client_stream_id").asText(),
                "X-Identity-Token",
                credentials.path("identity_token").asText());
    }

    static HttpResponse<String> refresh(int port, JsonNode credentials, String tenant, String user)
            throws Exception {
        return request(
                port,
                "POST",
                "/api/sessions/" + credentials.path("session_id").asText() + "/identity",
                Map.of(
                        "Authorization",
                        jwt(tenant, user, SCOPES),
                        "X-Session-Token",
                        credentials.path("resume_token").asText(),
                        "X-Client-Stream",
                        credentials.path("client_stream_id").asText()),
                null);
    }

    static void awaitConnectionClosed(WirePeer peer) throws Exception {
        assertTrue(peer.closed.handle((code, error) -> true).get(10, TimeUnit.SECONDS));
    }

    static int outputSequence(DistributedDeploymentTest.Cluster cluster, String run) {
        return cluster.db.queryForObject(
                "SELECT output_seq FROM agent_run WHERE run_id=?", Integer.class, run);
    }

    @ParameterizedTest
    @MethodSource("databases")
    @Timeout(240)
    void enforcesIdentityQuotaAndRevocationAcrossAuthenticatedRoles(String backend)
            throws Exception {
        try (var cluster = new DistributedDeploymentTest.Cluster(backend)) {
            int grpc = DistributedDeploymentTest.port();
            String target = "dns:///localhost:" + grpc;
            cluster.start("auth-runtime", "runtime", 0, grpc, "", settings());
            int gateway1 = cluster.start("auth-gateway1", "gateway", 0, 0, target, settings());
            int gateway2 = cluster.start("auth-gateway2", "gateway", 0, 0, target, settings());
            String base1 = "http://127.0.0.1:" + gateway1, base2 = "http://127.0.0.1:" + gateway2;
            assertEquals(401, createResponse(gateway1, null).statusCode());
            assertEquals(401, createResponse(gateway2, "Bearer invalid-jwt").statusCode());
            String wrongIssuer =
                    SessionSecurityTest.token(
                            "tenant-a",
                            "alice",
                            SCOPES,
                            "wrong-issuer",
                            "test-app",
                            System.currentTimeMillis() + 600000);
            assertEquals(401, createResponse(gateway2, wrongIssuer).statusCode());
            var alice = create(gateway1, "tenant-a", "alice", SCOPES);
            var bob = create(gateway2, "tenant-a", "bob", SCOPES);
            var charlie = create(gateway2, "tenant-b", "charlie", SCOPES);
            var reader = create(gateway1, "tenant-b", "reader", "runs:read");
            String aliceSession = alice.path("session_id").asText(),
                    bobSession = bob.path("session_id").asText(),
                    charlieSession = charlie.path("session_id").asText();
            assertEquals(
                    "tenant-a",
                    cluster.db.queryForObject(
                            "SELECT tenant_id FROM agent_session WHERE session_id=?",
                            String.class,
                            aliceSession));
            assertEquals(
                    "alice",
                    cluster.db.queryForObject(
                            "SELECT user_id FROM agent_session WHERE session_id=?",
                            String.class,
                            aliceSession));

            var document =
                    request(
                            gateway1,
                            "POST",
                            "/api/sessions/" + aliceSession + "/knowledge",
                            capability(alice),
                            "{\"title\":\"private\",\"content\":\"TENANT_A_PRIVATE_SENTINEL redis"
                                    + " reliability\"}");
            assertEquals(200, document.statusCode(), document.body());
            String documentId =
                    WirePeer.JSON.readTree(document.body()).path("document_id").asText();
            assertFalse(documentId.isBlank());
            assertEquals(
                    401,
                    request(
                                    gateway2,
                                    "GET",
                                    "/api/sessions/" + aliceSession + "/knowledge",
                                    capability(charlie),
                                    null)
                            .statusCode());
            var isolated =
                    request(
                            gateway2,
                            "POST",
                            "/api/sessions/" + charlieSession + "/knowledge/search",
                            capability(charlie),
                            "{\"query\":\"redis reliability\"}");
            assertEquals(200, isolated.statusCode(), isolated.body());
            assertTrue(WirePeer.JSON.readTree(isolated.body()).isEmpty());
            var wrongDelete =
                    request(
                            gateway2,
                            "DELETE",
                            "/api/sessions/" + charlieSession + "/knowledge/" + documentId,
                            capability(charlie),
                            null);
            assertEquals(200, wrongDelete.statusCode(), wrongDelete.body());
            assertFalse(WirePeer.JSON.readTree(wrongDelete.body()).path("deleted").asBoolean());
            assertTrue(
                    request(
                                    gateway2,
                                    "GET",
                                    "/api/sessions/" + aliceSession + "/knowledge",
                                    capability(alice),
                                    null)
                            .body()
                            .contains(documentId));

            String queued;
            long cursor;
            try (var original = new WirePeer(base1, alice, 0)) {
                assertEquals(401, refresh(gateway2, alice, "tenant-a", "bob").statusCode());
                assertEquals(401, refresh(gateway2, alice, "tenant-b", "alice").statusCode());
                var refreshed = refresh(gateway2, alice, "tenant-a", "alice");
                assertEquals(200, refreshed.statusCode(), refreshed.body());
                awaitConnectionClosed(original);
            }
            try (var original = new WirePeer(base1, alice, 0)) {
                queued = DistributedDeploymentTest.send(original, "queued with verified owner");
                assertEquals("CREATED", cluster.store.run(queued).status());
                cursor = original.cursor;
            }
            try (var resumed = new WirePeer(base2, alice, cursor);
                    var otherTenant = new WirePeer(base2, charlie, 0)) {
                assertEquals(
                        queued, resumed.snapshot().path("runs").get(0).path("run_id").asText());
                try (var limited = new WirePeer(base1, bob, 0)) {
                    limited.text("same tenant must share admission limit");
                    var rejected = limited.await("command.nack");
                    assertEquals("tenant_quota_exceeded", rejected.path("text").asText());
                    assertFalse(rejected.path("command_id").asText().isBlank());
                    assertEquals(1, rejected.path("expected_client_seq").asLong());
                    assertTrue(rejected.path("state").path("not_accepted").asBoolean());
                    assertEquals(
                            0,
                            cluster.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_run WHERE session_id=?",
                                    Integer.class,
                                    bobSession));
                }
                try (var denied = new WirePeer(base1, reader, 0)) {
                    denied.text("reader cannot execute through the runtime");
                    assertEquals(
                            "unauthorized", denied.await("command.nack").path("text").asText());
                    assertEquals(
                            0,
                            cluster.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_run WHERE session_id=?",
                                    Integer.class,
                                    reader.path("session_id").asText()));
                }
                String independent =
                        DistributedDeploymentTest.send(
                                otherTenant, "other tenant has its own admission slot");
                assertEquals("CREATED", cluster.store.run(independent).status());
                cluster.start("auth-worker1", "worker", 0, 0, "", settings());
                cluster.start("auth-worker2", "worker", 0, 0, "", settings());
                DistributedDeploymentTest.awaitRun(resumed, "generation.completed", queued);
                DistributedDeploymentTest.awaitRun(
                        otherTenant, "generation.completed", independent);
                assertTrue(
                        Set.of("auth-worker1", "auth-worker2")
                                .contains(cluster.store.run(queued).owner()));
                assertEquals("COMPLETED", cluster.store.run(independent).status());
                assertFalse(
                        otherTenant.snapshot().toString().contains("TENANT_A_PRIVATE_SENTINEL"));

                String running =
                        DistributedDeploymentTest.send(
                                resumed, "block this in-flight generation " + "权限撤销".repeat(120));
                DistributedDeploymentTest.awaitRun(resumed, "text.delta", running);
                assertEquals("RUNNING", cluster.store.run(running).status());
                String path = "/api/admin/tenants/tenant-a/identity-block",
                        body = "{\"user_id\":\"alice\",\"blocked\":true}";
                assertEquals(401, request(gateway1, "PUT", path, Map.of(), body).statusCode());
                assertEquals("RUNNING", cluster.store.run(running).status());
                var blocked =
                        request(
                                gateway1,
                                "PUT",
                                path,
                                Map.of("X-Admin-Key", "authenticated-cluster-admin"),
                                body);
                assertEquals(200, blocked.statusCode(), blocked.body());
                assertEquals("CANCELLED", cluster.store.run(running).status());
                int outputAtRevocation = outputSequence(cluster, running);
                awaitConnectionClosed(resumed);
                Thread.sleep(800);
                assertEquals(
                        outputAtRevocation,
                        outputSequence(cluster, running),
                        "remote worker must stop committing after revocation");
                assertTrue(
                        cluster.store.events(aliceSession, 0, 2048).stream()
                                .noneMatch(
                                        event ->
                                                event.getGenerationId().equals(running)
                                                        && event.getType()
                                                                .equals("generation.completed")));
                for (int gateway : List.of(gateway1, gateway2)) {
                    assertEquals(
                            401,
                            request(
                                            gateway,
                                            "GET",
                                            "/api/sessions/" + aliceSession,
                                            capability(alice),
                                            null)
                                    .statusCode());
                    assertEquals(
                            401,
                            createResponse(gateway, jwt("tenant-a", "alice", SCOPES)).statusCode());
                    assertEquals(401, refresh(gateway, alice, "tenant-a", "alice").statusCode());
                }
                try (var unaffected = new WirePeer(base1, bob, 0)) {
                    String afterBlock =
                            DistributedDeploymentTest.send(
                                    unaffected, "another owner in same tenant stays authorized");
                    DistributedDeploymentTest.awaitRun(
                            unaffected, "generation.completed", afterBlock);
                    assertEquals("COMPLETED", cluster.store.run(afterBlock).status());
                }
                assertEquals(
                        1,
                        cluster.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id='tenant-a'"
                                        + " AND user_id='alice' AND action_name='identity_blocked'",
                                Integer.class));
            }
        }
    }
}
