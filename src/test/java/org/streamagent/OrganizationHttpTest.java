package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:organization-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "agent.auth.issuer=test-issuer",
            "agent.auth.audience=test-app",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.organization.require-managed=true",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0"
        })
@org.springframework.context.annotation.Import(
        OrganizationHttpTest.ControlledModelConfiguration.class)
class OrganizationHttpTest {
    @org.springframework.boot.test.context.TestConfiguration
    static class ControlledModelConfiguration {
        @org.springframework.context.annotation.Bean
        @org.springframework.context.annotation.Primary
        ControlledModel controlledModel() {
            return new ControlledModel();
        }
    }

    static final class ControlledModel implements Models {
        final java.util.concurrent.BlockingQueue<String> started =
                new java.util.concurrent.LinkedBlockingQueue<>();

        public Flux<String> chat(List<Message> messages) {
            return Flux.defer(
                    () -> {
                        started.add(messages.getLast().content());
                        return Flux.never();
                    });
        }

        public Mono<String> transcribe(byte[] pcm) {
            return Mono.just("fixture transcription");
        }

        public Flux<byte[]> synthesize(String text) {
            return Flux.empty();
        }

        public String mode() {
            return "test";
        }
    }

    static final ObjectMapper JSON = new ObjectMapper();
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired ControlledModel model;

    String base() {
        return "http://127.0.0.1:" + port;
    }

    record Admin(String cookie, String csrf) {}

    HttpResponse<String> request(
            String method, String path, Object body, Map<String, String> headers) throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create(base() + path))
                        .header("Content-Type", "application/json");
        headers.forEach(request::header);
        request.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    Admin login() throws Exception {
        var response =
                request(
                        "POST",
                        "/api/admin/console/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        Map.of("Origin", base()));
        assertEquals(200, response.statusCode(), response.body());
        return new Admin(
                response.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                JSON.readTree(response.body()).path("csrfToken").asText());
    }

    HttpResponse<String> admin(Admin admin, String method, String path, Object body)
            throws Exception {
        return request(
                method,
                "/api/admin/console" + path,
                body,
                Map.of("Cookie", admin.cookie(), "Origin", base(), "X-CSRF-Token", admin.csrf()));
    }

    JsonNode save(Admin admin, String path, Object body) throws Exception {
        var response = admin(admin, "PUT", path, body);
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    static Map<String, Object> organization(String tenant) {
        return Map.of(
                "tenantId",
                tenant,
                "revision",
                0,
                "name",
                tenant,
                "managed",
                true,
                "enabled",
                true,
                "updatedAt",
                0);
    }

    static Map<String, Object> role(String id, long revision, List<String> scopes) {
        return Map.of(
                "id",
                id,
                "revision",
                revision,
                "name",
                id,
                "enabled",
                true,
                "permissions",
                scopes,
                "allowedAgents",
                List.of("default"),
                "updatedAt",
                0);
    }

    static Map<String, Object> member(String user, String role) {
        return Map.of(
                "userId",
                user,
                "revision",
                0,
                "displayName",
                user,
                "enabled",
                true,
                "roleIds",
                List.of(role),
                "updatedAt",
                0);
    }

    String jwt(String tenant, String user) throws Exception {
        return SessionSecurityTest.token(
                tenant,
                user,
                "runs:read runs:execute runs:cancel knowledge:read",
                "test-issuer",
                "test-app",
                System.currentTimeMillis() + 120000);
    }

    ObjectNode create(String tenant, String user) throws Exception {
        String jwt = jwt(tenant, user);
        var response =
                request(
                        "POST",
                        "/api/sessions",
                        Map.of("client_stream_id", UUID.randomUUID().toString()),
                        Map.of("Authorization", jwt));
        assertEquals(200, response.statusCode(), response.body());
        var result = (ObjectNode) JSON.readTree(response.body());
        result.put("identity_token", jwt);
        return result;
    }

    Map<String, String> owner(JsonNode c) {
        return Map.of(
                "Authorization",
                "Bearer " + c.path("resume_token").asText(),
                "X-Client-Stream",
                c.path("client_stream_id").asText(),
                "X-Identity-Token",
                c.path("identity_token").asText());
    }

    @Test
    void organizationWritesRequireIndependentAdminProofAndRejectConflictsAndForeignRoleAssignments()
            throws Exception {
        String path = "/tenants/admin-org/organization";
        var org = organization("admin-org");
        assertEquals(
                401,
                request(
                                "PUT",
                                "/api/admin/console" + path,
                                org,
                                Map.of(
                                        "Authorization",
                                        jwt("admin-org", "alice"),
                                        "Origin",
                                        base()))
                        .statusCode());
        var admin = login();
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/admin/console" + path,
                                org,
                                Map.of("Cookie", admin.cookie(), "Origin", base()))
                        .statusCode());
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/admin/console" + path,
                                org,
                                Map.of(
                                        "Cookie",
                                        admin.cookie(),
                                        "Origin",
                                        "https://foreign.example",
                                        "X-CSRF-Token",
                                        admin.csrf()))
                        .statusCode());
        assertEquals(400, admin(admin, "PUT", path, organization("wrong-tenant")).statusCode());
        save(admin, path, org);
        assertEquals(409, admin(admin, "PUT", path, org).statusCode());
        var reader = role("reader", 0, List.of("runs:read"));
        save(admin, "/tenants/admin-org/roles/reader", reader);
        assertEquals(
                409, admin(admin, "PUT", "/tenants/admin-org/roles/reader", reader).statusCode());
        save(admin, "/tenants/other-org/organization", organization("other-org"));
        assertEquals(
                404,
                admin(admin, "PUT", "/tenants/other-org/members/alice", member("alice", "reader"))
                        .statusCode());
        assertEquals(
                400,
                admin(admin, "PUT", "/tenants/admin-org/members/alice", member("bob", "reader"))
                        .statusCode());
        save(admin, "/tenants/admin-org/members/alice", member("alice", "reader"));
        var directory = admin(admin, "GET", "/tenants/admin-org/users", null);
        assertTrue(directory.body().contains("alice"));
        assertEquals(
                1,
                JSON.readTree(
                                admin(admin, "GET", "/tenants/admin-org/members?limit=1", null)
                                        .body())
                        .path("items")
                        .size());
        assertEquals(
                400,
                admin(admin, "GET", "/tenants/admin-org/members?limit=101", null).statusCode());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id='admin-org' AND"
                                + " action_name='organization_member_updated'",
                        Integer.class));
        var missing =
                request(
                        "POST",
                        "/api/sessions",
                        Map.of("client_stream_id", "not-a-member"),
                        Map.of("Authorization", jwt("admin-org", "outsider")));
        assertEquals(401, missing.statusCode());
        assertEquals(
                401,
                request(
                                "GET",
                                "/api/identity",
                                null,
                                Map.of("Authorization", jwt("unprovisioned", "alice")))
                        .statusCode());
        var staged = new HashMap<>(organization("staged"));
        staged.put("managed", false);
        save(admin, "/tenants/staged/organization", staged);
        assertEquals(
                401,
                request(
                                "GET",
                                "/api/identity",
                                null,
                                Map.of("Authorization", jwt("staged", "alice")))
                        .statusCode());
    }

    @Test
    void roleRevocationCancelsRealWsRunAndOldWideJwtCannotRegainExecutionAfterReconnect()
            throws Exception {
        String tenant = "wire-org", root = "/tenants/" + tenant;
        var admin = login();
        save(admin, root + "/organization", organization(tenant));
        save(
                admin,
                root + "/roles/writer",
                role(
                        "writer",
                        0,
                        List.of("runs:read", "runs:execute", "runs:cancel", "knowledge:read")));
        save(admin, root + "/members/alice", member("alice", "writer"));
        save(admin, root + "/members/bob", member("bob", "writer"));
        var credentials = create(tenant, "alice");
        String session = credentials.path("session_id").asText();
        var foreign = new HashMap<>(owner(credentials));
        foreign.put("X-Identity-Token", jwt(tenant, "bob"));
        assertEquals(401, request("GET", "/api/sessions/" + session, null, foreign).statusCode());
        try (var peer = new WirePeer(base(), credentials, 0)) {
            peer.text("must be cancelled by role change");
            var ack = peer.acks.poll(3, TimeUnit.SECONDS);
            assertNotNull(ack);
            String run = ack.path("run_id").asText();
            assertFalse(run.isEmpty());
            assertEquals(
                    "must be cancelled by role change", model.started.poll(5, TimeUnit.SECONDS));
            assertEquals(
                    "RUNNING",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run));
            save(admin, root + "/roles/writer", role("writer", 1, List.of("runs:read")));
            peer.closed.get(3, TimeUnit.SECONDS);
            assertEquals(
                    "CANCELLED",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run));
            assertEquals(
                    "CANCELLED",
                    db.queryForObject(
                            "SELECT status FROM agent_run_attempt WHERE run_id=?",
                            String.class,
                            run));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_transition WHERE run_id=? AND"
                                    + " kind='RUN' AND to_status='CANCELLED' AND"
                                    + " reason_code='role_changed'",
                            Integer.class,
                            run));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                            Long.class,
                            session));
            try (var resumed = new WirePeer(base(), credentials, 0)) {
                assertTrue(
                        resumed.durable.stream()
                                .anyMatch(
                                        event ->
                                                event.path("type")
                                                        .asText()
                                                        .equals("generation.cancelled")));
                resumed.text("same wide JWT must not bypass role ceiling");
                assertEquals("unauthorized", resumed.await("command.nack").path("text").asText());
                assertEquals(
                        1,
                        db.queryForObject(
                                "SELECT COUNT(*) FROM agent_run WHERE session_id=?",
                                Integer.class,
                                session));
                assertEquals(
                        200,
                        request("GET", "/api/sessions/" + session, null, owner(credentials))
                                .statusCode());
                assertEquals(
                        403,
                        request(
                                        "GET",
                                        "/api/sessions/" + session + "/knowledge",
                                        null,
                                        owner(credentials))
                                .statusCode());
            }
        }
    }

    @Test
    void sharedKnowledgeConsoleAndSearchEnforceCsrfTenantAclAndRevokedSessionHistory()
            throws Exception {
        String tenant = "shared-http", root = "/tenants/" + tenant;
        var admin = login();
        save(admin, root + "/organization", organization(tenant));
        save(
                admin,
                root + "/roles/reader",
                role("reader", 0, List.of("runs:read", "runs:execute", "knowledge:read")));
        save(admin, root + "/members/alice", member("alice", "reader"));
        save(admin, root + "/members/bob", member("bob", "reader"));
        String path = root + "/knowledge/team";
        var library =
                new HashMap<String, Object>(
                        Map.of(
                                "id",
                                "team",
                                "revision",
                                0,
                                "name",
                                "Shared handbook",
                                "enabled",
                                true,
                                "readUsers",
                                List.of("alice"),
                                "readRoles",
                                List.of(),
                                "allowedAgents",
                                List.of("default"),
                                "updatedAt",
                                0));
        assertEquals(
                401,
                request(
                                "GET",
                                "/api/admin/console" + root + "/knowledge",
                                null,
                                Map.of("Authorization", jwt(tenant, "alice")))
                        .statusCode());
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/admin/console" + path,
                                library,
                                Map.of("Cookie", admin.cookie(), "Origin", base()))
                        .statusCode());
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/admin/console" + path,
                                library,
                                Map.of(
                                        "Cookie",
                                        admin.cookie(),
                                        "Origin",
                                        "https://foreign.example",
                                        "X-CSRF-Token",
                                        admin.csrf()))
                        .statusCode());
        save(admin, path, library);
        var added =
                admin(
                        admin,
                        "POST",
                        path + "/documents",
                        Map.of(
                                "revision",
                                1,
                                "title",
                                "Orchid manual",
                                "source",
                                "team",
                                "content",
                                "orchid shared handbook"));
        assertEquals(201, added.statusCode(), added.body());
        assertEquals(
                409,
                admin(
                                admin,
                                "POST",
                                path + "/documents",
                                Map.of("revision", 1, "title", "Stale", "content", "stale"))
                        .statusCode());
        var c = create(tenant, "alice");
        String session = c.path("session_id").asText();
        try (var peer = new WirePeer(base(), c, 0)) {
            var search =
                    request(
                            "POST",
                            "/api/sessions/" + session + "/knowledge/search",
                            Map.of("query", "orchid"),
                            owner(c));
            assertEquals(200, search.statusCode(), search.body());
            assertTrue(search.body().contains("shared handbook"));
            var bob = create(tenant, "bob");
            var forbiddenSearch =
                    request(
                            "POST",
                            "/api/sessions/"
                                    + bob.path("session_id").asText()
                                    + "/knowledge/search",
                            Map.of("query", "orchid"),
                            owner(bob));
            assertEquals(200, forbiddenSearch.statusCode());
            assertEquals(0, JSON.readTree(forbiddenSearch.body()).size());
            peer.text("orchid task");
            assertNotNull(peer.acks.poll(3, TimeUnit.SECONDS));
            assertEquals("orchid task", model.started.poll(5, TimeUnit.SECONDS));
            library.put("revision", 2);
            library.put("readUsers", List.of("bob"));
            save(admin, path, library);
            peer.closed.get(3, TimeUnit.SECONDS);
            assertEquals(
                    401, request("GET", "/api/sessions/" + session, null, owner(c)).statusCode());
            assertEquals(
                    401,
                    request(
                                    "POST",
                                    "/api/sessions/" + session + "/knowledge/search",
                                    Map.of("query", "orchid"),
                                    owner(c))
                            .statusCode());
            assertEquals(
                    "CANCELLED",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE session_id=?",
                            String.class,
                            session));
            var newSession = create(tenant, "alice");
            assertEquals(
                    200,
                    request(
                                    "GET",
                                    "/api/sessions/" + newSession.path("session_id").asText(),
                                    null,
                                    owner(newSession))
                            .statusCode());
        }
    }
}
