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
import org.streamagent.infrastructure.persistence.DurableStore;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:current-user-owner;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "agent.auth.issuer=test-issuer",
            "agent.auth.audience=test-app",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0"
        })
class CurrentUserOwnershipHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String SCOPES =
            "runs:read runs:execute runs:cancel knowledge:read knowledge:write memory:read"
                    + " memory:write tenant:usage";
    @LocalServerPort int port;
    @Autowired DurableStore store;
    @Autowired JdbcTemplate db;

    String base() {
        return "http://127.0.0.1:" + port;
    }

    String token(String tenant, String user, String scopes, long expires) throws Exception {
        return SessionSecurityTest.token(tenant, user, scopes, "test-issuer", "test-app", expires);
    }

    HttpResponse<String> request(
            String method, String path, Object body, JsonNode credentials, String proof)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create(base() + path))
                        .header("Content-Type", "application/json");
        if (credentials != null)
            request.header("Authorization", "Bearer " + credentials.path("resume_token").asText())
                    .header("X-Client-Stream", credentials.path("client_stream_id").asText());
        if (proof != null) request.header("X-Identity-Token", proof);
        request.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    ObjectNode create(String bearer) throws Exception {
        var response =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(URI.create(base() + "/api/sessions"))
                                        .header("Authorization", bearer)
                                        .header("Content-Type", "application/json")
                                        .POST(
                                                HttpRequest.BodyPublishers.ofString(
                                                        JSON.writeValueAsString(
                                                                Map.of(
                                                                        "client_stream_id",
                                                                        UUID.randomUUID()
                                                                                .toString()))))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.headers().firstValue("cache-control").orElse("").contains("no-store"));
        var credentials = (ObjectNode) JSON.readTree(response.body());
        credentials.put("identity_token", bearer);
        return credentials;
    }

    String seed(ObjectNode credentials) {
        String session = credentials.path("session_id").asText();
        var binding =
                store.attach(
                        session,
                        credentials.path("resume_token").asText(),
                        credentials.path("client_stream_id").asText(),
                        0);
        var accepted = store.accept(binding, DurableStoreTest.command(1, "PRIVATE_USER_QUESTION"));
        var run = store.claim(accepted.runId(), "ownership-fixture", 10000);
        store.complete(run, "PRIVATE_USER_ANSWER");
        return run.id();
    }

    @Test
    void everySessionSurfaceRequiresCurrentOwnerAndResourceScopeIncludingEncodedPaths()
            throws Exception {
        long expires = System.currentTimeMillis() + 120000;
        String alice = token("tenant-A", "alice", SCOPES, expires),
                bob = token("tenant-A", "bob", SCOPES, expires),
                otherTenant = token("tenant-a", "alice", SCOPES, expires);
        var credentials = create(alice);
        String session = credentials.path("session_id").asText(),
                run = seed(credentials),
                root = "/api/sessions/" + session;
        for (String path :
                List.of(
                        root,
                        root + "/agents",
                        root + "/metrics",
                        root + "/knowledge",
                        root + "/memory",
                        root + "/tenant-usage",
                        root + "/runs/" + run + "/context",
                        root + "/runs/" + run + "/tools",
                        root + "/runs/" + run + "/steps")) {
            for (String proof : Arrays.asList(null, bob, otherTenant)) {
                var response = request("GET", path, null, credentials, proof);
                assertEquals(401, response.statusCode(), path + ": " + response.body());
                assertFalse(response.body().contains("PRIVATE_USER"));
            }
        }
        for (String path :
                List.of(
                        "/%61pi/sessions/" + session,
                        "/api/sessions;matrix=1/" + session,
                        "/api/sessions/" + session + "%2Fchild"))
            assertEquals(401, request("GET", path, null, credentials, null).statusCode(), path);
        String reader = token("tenant-A", "alice", "runs:read", expires);
        assertEquals(200, request("GET", root, null, credentials, reader).statusCode());
        assertEquals(
                403, request("GET", root + "/knowledge", null, credentials, reader).statusCode());
        assertEquals(
                403,
                request(
                                "PUT",
                                root + "/memory/key",
                                Map.of("text", "must not write"),
                                credentials,
                                reader)
                        .statusCode());
        String resourceReader =
                token("tenant-A", "alice", "runs:read knowledge:read memory:read", expires);
        for (String resource : List.of("/knowledge", "/memory")) {
            assertEquals(
                    200,
                    request("HEAD", root + resource, null, credentials, resourceReader)
                            .statusCode());
            assertEquals(
                    403, request("HEAD", root + resource, null, credentials, reader).statusCode());
        }
        var duplicated =
                HttpRequest.newBuilder(URI.create(base() + root))
                        .header(
                                "Authorization",
                                "Bearer " + credentials.path("resume_token").asText())
                        .header("X-Client-Stream", credentials.path("client_stream_id").asText())
                        .header("X-Identity-Token", alice)
                        .header("X-Identity-Token", bob)
                        .build();
        assertEquals(
                401,
                HttpClient.newHttpClient()
                        .send(duplicated, HttpResponse.BodyHandlers.discarding())
                        .statusCode());
        String ownerOnly = token("tenant-A", "alice", "profile:read", expires);
        assertEquals(200, request("DELETE", root, null, credentials, ownerOnly).statusCode());
    }

    @Test
    void verifiedAccountAndExpiredSessionOwnerMigrationReturnOnlySafeMetadata() throws Exception {
        long expires = System.currentTimeMillis() + 120000;
        String alice = token("tenant-M", "alice", SCOPES, expires),
                foreign = token("tenant-M", "bob", SCOPES, expires);
        var credentials = create(alice);
        seed(credentials);
        String root = "/api/sessions/" + credentials.path("session_id").asText();
        var identity =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(URI.create(base() + "/api/identity"))
                                        .header("Authorization", alice)
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, identity.statusCode());
        assertTrue(identity.headers().firstValue("cache-control").orElse("").contains("no-store"));
        var account = JSON.readTree(identity.body());
        assertEquals(
                Set.of("tenant", "user", "displayName", "expiresAt", "accountKey"),
                new HashSet<>(JSON.convertValue(account, Map.class).keySet()));
        assertEquals("tenant-M", account.path("tenant").asText());
        assertTrue(account.path("accountKey").asText().matches("[a-f0-9]{64}"));
        assertFalse(identity.body().contains(alice));
        db.update(
                "UPDATE agent_session SET identity_expires_at=0 WHERE session_id=?",
                credentials.path("session_id").asText());
        assertEquals(401, request("GET", root, null, credentials, alice).statusCode());
        var owner = request("GET", root + "/owner", null, credentials, alice);
        assertEquals(200, owner.statusCode());
        assertTrue(owner.headers().firstValue("cache-control").orElse("").contains("no-store"));
        var metadata = JSON.readTree(owner.body());
        assertEquals(3, metadata.size());
        assertEquals(account.path("accountKey"), metadata.path("accountKey"));
        assertFalse(owner.body().contains("PRIVATE_USER"));
        assertEquals(200, request("HEAD", root + "/owner", null, credentials, alice).statusCode());
        assertEquals(401, request("GET", root + "/owner", null, credentials, foreign).statusCode());
        var invalid = credentials.deepCopy();
        invalid.put("resume_token", "invalid");
        assertEquals(401, request("GET", root + "/owner", null, invalid, alice).statusCode());
        invalid = credentials.deepCopy();
        invalid.put("client_stream_id", "wrong-stream");
        assertEquals(401, request("GET", root + "/owner", null, invalid, alice).statusCode());
        var refresh =
                HttpRequest.newBuilder(URI.create(base() + root + "/identity"))
                        .header("Authorization", alice)
                        .header("X-Session-Token", credentials.path("resume_token").asText())
                        .header("X-Client-Stream", credentials.path("client_stream_id").asText())
                        .POST(HttpRequest.BodyPublishers.noBody())
                        .build();
        assertEquals(
                200,
                HttpClient.newHttpClient()
                        .send(refresh, HttpResponse.BodyHandlers.discarding())
                        .statusCode());
        store.revoke(credentials.path("session_id").asText());
        assertEquals(401, request("GET", root + "/owner", null, credentials, alice).statusCode());
    }

    static final class RawSocket implements AutoCloseable {
        final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        final WebSocket socket;
        final CompletableFuture<Integer> closed = new CompletableFuture<>();

        RawSocket(String base, JsonNode credentials, String proof) throws Exception {
            socket =
                    HttpClient.newHttpClient()
                            .newWebSocketBuilder()
                            .buildAsync(
                                    URI.create(base.replace("http:", "ws:") + "/ws"),
                                    new WebSocket.Listener() {
                                        final StringBuilder buffer = new StringBuilder();

                                        public void onOpen(WebSocket socket) {
                                            socket.request(1);
                                        }

                                        public CompletionStage<?> onClose(
                                                WebSocket socket, int code, String reason) {
                                            closed.complete(code);
                                            return null;
                                        }

                                        public void onError(WebSocket socket, Throwable failure) {
                                            closed.completeExceptionally(failure);
                                        }

                                        public CompletionStage<?> onText(
                                                WebSocket socket, CharSequence text, boolean last) {
                                            buffer.append(text);
                                            if (last) {
                                                try {
                                                    events.add(JSON.readTree(buffer.toString()));
                                                } catch (Exception ex) {
                                                    throw new IllegalStateException(ex);
                                                }
                                                buffer.setLength(0);
                                            }
                                            socket.request(1);
                                            return null;
                                        }
                                    })
                            .join();
            var resume = new LinkedHashMap<String, Object>();
            resume.put("type", "session.resume");
            resume.put("session_id", credentials.path("session_id").asText());
            resume.put("resume_token", credentials.path("resume_token").asText());
            resume.put("client_stream_id", credentials.path("client_stream_id").asText());
            resume.put("last_server_seq", 0);
            if (proof != null) resume.put("identity_token", proof);
            socket.sendText(JSON.writeValueAsString(resume), true).join();
        }

        @Override
        public void close() {
            socket.abort();
        }
    }

    @Test
    void websocketRequiresCurrentOwnerProofAndNarrowCallerCannotSubmitUsingWiderStoredSession()
            throws Exception {
        long expires = System.currentTimeMillis() + 120000;
        String alice = token("tenant-W", "alice", SCOPES, expires),
                bob = token("tenant-W", "bob", SCOPES, expires);
        var credentials = create(alice);
        seed(credentials);
        String session = credentials.path("session_id").asText();
        long epoch =
                db.queryForObject(
                        "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                        Long.class,
                        session);
        for (String proof : Arrays.asList(null, bob))
            try (var socket = new RawSocket(base(), credentials, proof)) {
                assertEquals(4401, socket.closed.get(3, TimeUnit.SECONDS));
                for (var event : socket.events) {
                    assertEquals(0, event.path("server_seq").asLong());
                    assertFalse(event.toString().contains("PRIVATE_USER"));
                    assertFalse(event.path("type").asText().equals("session.ready"));
                }
                assertEquals(
                        epoch,
                        db.queryForObject(
                                "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                                Long.class,
                                session));
            }
        var invalidCapability = credentials.deepCopy();
        invalidCapability.put("resume_token", "invalid");
        try (var socket = new RawSocket(base(), invalidCapability, alice)) {
            var rejected = socket.events.poll(3, TimeUnit.SECONDS);
            assertNotNull(rejected);
            assertEquals("command.nack", rejected.path("type").asText());
            assertEquals("unauthorized", rejected.path("text").asText());
            assertFalse(socket.closed.isDone());
            assertEquals(
                    epoch,
                    db.queryForObject(
                            "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                            Long.class,
                            session));
        }
        var reader = credentials.deepCopy();
        reader.put("identity_token", token("tenant-W", "alice", "runs:read", expires));
        try (var peer = new WirePeer(base(), reader, 0)) {
            peer.text("must not execute");
            var nack = peer.await("command.nack");
            assertEquals("unauthorized", nack.path("text").asText());
            assertTrue(nack.path("state").path("not_accepted").asBoolean());
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE session_id=?",
                            Integer.class,
                            session));
        }
    }

    @Test
    void websocketStopsWhenCurrentProofExpires() throws Exception {
        String jwt = token("tenant-E", "alice", SCOPES, System.currentTimeMillis() + 120000);
        var credentials = create(jwt);
        credentials.put(
                "identity_token",
                token("tenant-E", "alice", "runs:read", System.currentTimeMillis() + 3500));
        try (var peer = new WirePeer(base(), credentials, 0)) {
            assertNotNull(peer.closed.get(8, TimeUnit.SECONDS));
        }
    }
}
