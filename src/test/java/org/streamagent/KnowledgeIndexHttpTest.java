package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:knowledge-index-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
class KnowledgeIndexHttpTest {
    @LocalServerPort int port;

    private HttpResponse<String> call(
            WirePeer owner, String session, String method, String path, Object body)
            throws Exception {
        return HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + port
                                                        + "/api/sessions/"
                                                        + session
                                                        + path))
                                .header(
                                        "Authorization",
                                        "Bearer " + owner.credentials.path("resume_token").asText())
                                .header(
                                        "X-Client-Stream",
                                        owner.credentials.path("client_stream_id").asText())
                                .header("Content-Type", "application/json")
                                .method(
                                        method,
                                        HttpRequest.BodyPublishers.ofString(
                                                WirePeer.JSON.writeValueAsString(body)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void importReplaceAndRebuildRetainAuthorizationAndExposeCasConflicts() throws Exception {
        try (var peer = new WirePeer(port);
                var other = new WirePeer(port)) {
            String session = peer.credentials.path("session_id").asText(),
                    foreign = other.credentials.path("session_id").asText();
            var imported =
                    Map.of(
                            "title",
                            "guide",
                            "source",
                            "manual://fixture",
                            "format",
                            "text/markdown",
                            "content_base64",
                            Base64.getEncoder()
                                    .encodeToString(
                                            "# Redis\n恢复使用游标".getBytes(StandardCharsets.UTF_8)));
            assertEquals(
                    401, call(peer, foreign, "POST", "/knowledge/import", imported).statusCode());
            var created = call(peer, session, "POST", "/knowledge/import", imported);
            assertEquals(200, created.statusCode());
            String id = WirePeer.JSON.readTree(created.body()).path("document_id").asText();
            assertEquals(1, WirePeer.JSON.readTree(created.body()).path("revision").asLong());
            var replacement =
                    Map.of(
                            "expected_revision",
                            1,
                            "title",
                            "guide",
                            "source",
                            "manual://fixture",
                            "content",
                            "Java 新版内容");
            assertEquals(
                    401, call(peer, foreign, "PUT", "/knowledge/" + id, replacement).statusCode());
            assertEquals(
                    404, call(other, foreign, "PUT", "/knowledge/" + id, replacement).statusCode());
            assertEquals(
                    400,
                    call(peer, session, "POST", "/knowledge/" + id + "/rebuild", Map.of())
                            .statusCode());
            assertEquals(
                    200, call(peer, session, "PUT", "/knowledge/" + id, replacement).statusCode());
            assertEquals(
                    409, call(peer, session, "PUT", "/knowledge/" + id, replacement).statusCode());
            var rebuilt =
                    call(
                            peer,
                            session,
                            "POST",
                            "/knowledge/" + id + "/rebuild",
                            Map.of(
                                    "expected_revision",
                                    2,
                                    "index",
                                    Map.of("chunk_characters", 300, "overlap_characters", 40)));
            assertEquals(200, rebuilt.statusCode());
            assertEquals(3, WirePeer.JSON.readTree(rebuilt.body()).path("revision").asLong());
            var hits =
                    WirePeer.JSON.readTree(
                            call(
                                            peer,
                                            session,
                                            "POST",
                                            "/knowledge/search",
                                            Map.of("query", "Java"))
                                    .body());
            assertEquals(3, hits.get(0).path("document_revision").asLong());
            assertEquals("bm25-v1:300:40", hits.get(0).path("index_version").asText());
            assertEquals(
                    400,
                    call(
                                    peer,
                                    session,
                                    "POST",
                                    "/knowledge/import",
                                    Map.of(
                                            "title",
                                            "bad",
                                            "format",
                                            "application/pdf",
                                            "content_base64",
                                            "eA=="))
                            .statusCode());
        }
    }

    @Test
    void largestUtf8CodePointsFitTheBoundedImportEnvelope() throws Exception {
        try (var peer = new WirePeer(port)) {
            String session = peer.credentials.path("session_id").asText();
            var body =
                    Map.of(
                            "title",
                            "max",
                            "format",
                            "text/plain",
                            "content_base64",
                            Base64.getEncoder()
                                    .encodeToString(
                                            "😀".repeat(64000).getBytes(StandardCharsets.UTF_8)));
            var response = call(peer, session, "POST", "/knowledge/import", body);
            assertEquals(200, response.statusCode());
            assertEquals(1, WirePeer.JSON.readTree(response.body()).path("revision").asLong());
        }
    }
}
