package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.integration.GoogleGmail;
import org.streamagent.domain.security.UserLogins;

import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class GoogleGmailTest {
    static UserLogins.LoginSession user(String name) {
        return new UserLogins.LoginSession(
                "session-" + name,
                "csrf",
                "local",
                name,
                System.currentTimeMillis() + 600000,
                false,
                name,
                true);
    }

    static GoogleGmail service(DurableStoreTest.Fixture f, HttpClient http) {
        var g = new GoogleGmail(f.db, ApiPlatformTest.JSON);
        ReflectionTestUtils.setField(g, "clientId", "fixture-client");
        ReflectionTestUtils.setField(g, "secret", "fixture-secret");
        ReflectionTestUtils.setField(
                g, "encryptionKey", Base64.getEncoder().encodeToString(new byte[32]));
        ReflectionTestUtils.setField(
                g, "redirects", "http://localhost:18080/api/login/google/callback");
        ReflectionTestUtils.setField(g, "http", http);
        return g;
    }

    static String state(String url) {
        return Arrays.stream(URI.create(url).getRawQuery().split("&"))
                .filter(v -> v.startsWith("state="))
                .map(v -> URLDecoder.decode(v.substring(6), StandardCharsets.UTF_8))
                .findFirst()
                .orElseThrow();
    }

    @SuppressWarnings("unchecked")
    static HttpResponse<InputStream> response(String value) {
        var r = (HttpResponse<InputStream>) mock(HttpResponse.class);
        when(r.statusCode()).thenReturn(200);
        when(r.body()).thenReturn(new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8)));
        return r;
    }

    @Test
    void authorizationIsBoundToSessionAndCredentialsAreEncrypted() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var http = mock(HttpClient.class);
            when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(
                            i ->
                                    response(
                                            "{\"scope\":\"https://www.googleapis.com/auth/gmail.compose\",\"refresh_token\":\"private-refresh\"}"));
            var g = service(f, http);
            var a = user("alice");
            String url = g.start(a, "http://localhost:18080/api/login/google/callback");
            assertTrue(url.contains("code_challenge_method=S256"));
            String state = state(url);
            assertThrows(GoogleGmail.Failure.class, () -> g.complete(user("bob"), state, "code"));
            verifyNoInteractions(http);
            g.complete(a, state, "code");
            String cipher =
                    f.db.queryForObject(
                            "SELECT token_cipher FROM agent_google_connection", String.class);
            assertFalse(cipher.contains("private-refresh"));
            assertEquals(true, g.status(a).get("connected"));
            assertEquals(false, g.status(user("bob")).get("connected"));
            assertThrows(GoogleGmail.Failure.class, () -> g.complete(a, state, "code"));
            verify(http, times(1))
                    .send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
            g.disconnect(a);
            assertEquals(false, g.status(a).get("connected"));
        }
    }

    @Test
    void completeBodyIsSentOnceAndDraftReplayNeverDuplicatesWrites() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var http = mock(HttpClient.class);
            AtomicInteger drafts = new AtomicInteger();
            var capturedBody = new java.util.concurrent.atomic.AtomicReference<String>();
            when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(
                            i -> {
                                HttpRequest r = i.getArgument(0);
                                if (r.uri().getPath().endsWith("/drafts")) {
                                    drafts.incrementAndGet();
                                    var buffers =
                                            reactor.adapter.JdkFlowAdapter.flowPublisherToFlux(
                                                            r.bodyPublisher().orElseThrow())
                                                    .collectList()
                                                    .block();
                                    var out = new ByteArrayOutputStream();
                                    for (var buffer : buffers) {
                                        byte[] bytes = new byte[buffer.remaining()];
                                        buffer.get(bytes);
                                        out.write(bytes);
                                    }
                                    String raw =
                                            ApiPlatformTest.JSON
                                                    .readTree(out.toByteArray())
                                                    .path("message")
                                                    .path("raw")
                                                    .asText();
                                    String mime =
                                            new String(
                                                    Base64.getUrlDecoder().decode(raw),
                                                    StandardCharsets.UTF_8);
                                    capturedBody.set(
                                            new String(
                                                    Base64.getMimeDecoder()
                                                            .decode(
                                                                    mime.substring(
                                                                            mime.indexOf("\r\n\r\n")
                                                                                    + 4)),
                                                    StandardCharsets.UTF_8));
                                    return response("{\"id\":\"r123\"}");
                                }
                                return response(
                                        "{\"scope\":\"https://www.googleapis.com/auth/gmail.compose\",\"refresh_token\":\"refresh\",\"access_token\":\"access\"}");
                            });
            var g = service(f, http);
            var a = user("alice");
            g.complete(
                    a,
                    state(g.start(a, "http://localhost:18080/api/login/google/callback")),
                    "code");
            String operation = UUID.randomUUID().toString(), body = "正文\n".repeat(15000);
            assertEquals("r123", g.draft(a, operation, "[VOTE] Test", body).get("draftId"));
            assertEquals("r123", g.draft(a, operation, "[VOTE] Test", body).get("draftId"));
            assertEquals(1, drafts.get());
            assertEquals(body, capturedBody.get());
            assertEquals(
                    "gmail_operation_conflict",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () -> g.draft(a, operation, "changed", body))
                            .code);
            assertThrows(
                    GoogleGmail.Failure.class,
                    () -> g.draft(user("bob"), operation, "[VOTE] Test", body));
            assertEquals(1, drafts.get());
        }
    }

    @Test
    void uncertainWriteCannotBeRetriedAsAnotherWrite() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var http = mock(HttpClient.class);
            AtomicInteger writes = new AtomicInteger();
            when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(
                            i -> {
                                HttpRequest r = i.getArgument(0);
                                if (r.uri().getPath().endsWith("/drafts")) {
                                    writes.incrementAndGet();
                                    throw new IOException("private upstream details");
                                }
                                return response(
                                        "{\"scope\":\"https://www.googleapis.com/auth/gmail.compose\",\"refresh_token\":\"refresh\",\"access_token\":\"access\"}");
                            });
            var g = service(f, http);
            var a = user("alice");
            g.complete(
                    a,
                    state(g.start(a, "http://localhost:18080/api/login/google/callback")),
                    "code");
            String op = UUID.randomUUID().toString();
            assertEquals(
                    "gmail_draft_outcome_unknown",
                    assertThrows(GoogleGmail.Failure.class, () -> g.draft(a, op, "Subject", "Body"))
                            .code);
            assertThrows(GoogleGmail.Failure.class, () -> g.draft(a, op, "Subject", "Body"));
            assertEquals(1, writes.get());
        }
    }

    @Test
    void connectivityCheckIsReadOnlyAndSanitizesGoogleErrors() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var http = mock(HttpClient.class);
            when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(
                            i -> {
                                HttpRequest r = i.getArgument(0);
                                if (r.method().equals("GET")) {
                                    var result =
                                            response(
                                                    "{\"error\":{\"message\":\"private upstream"
                                                        + " message\",\"errors\":[{\"reason\":\"accessNotConfigured\"}],\"details\":[{\"reason\":\"SERVICE_DISABLED\"}]}}");
                                    when(result.statusCode()).thenReturn(403);
                                    return result;
                                }
                                return response(
                                        "{\"scope\":\"https://www.googleapis.com/auth/gmail.compose\",\"refresh_token\":\"refresh\",\"access_token\":\"access\"}");
                            });
            var g = service(f, http);
            var a = user("alice");
            g.complete(
                    a,
                    state(g.start(a, "http://localhost:18080/api/login/google/callback")),
                    "code");
            var result = g.check(a);
            assertEquals(403, result.get("upstreamStatus"));
            assertEquals(Set.of("SERVICE_DISABLED", "accessNotConfigured"), result.get("reasons"));
            assertFalse(result.toString().contains("private"));
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_google_draft", Integer.class));
            assertThrows(GoogleGmail.Failure.class, () -> g.check(user("bob")));
        }
    }

    @Test
    void aliasSettingsScopeIsRequestedOnlyOnExplicitOptIn() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var g = service(f, mock(HttpClient.class));
            var user = user("alice");
            String ordinary =
                    URLDecoder.decode(
                            g.start(user, "http://localhost:18080/api/login/google/callback"),
                            StandardCharsets.UTF_8);
            assertFalse(ordinary.contains("gmail.settings.basic"));
            String aliases =
                    URLDecoder.decode(
                            g.start(user, "http://localhost:18080/api/login/google/callback", true),
                            StandardCharsets.UTF_8);
            assertTrue(aliases.contains("gmail.settings.basic"));
            assertTrue(aliases.contains("gmail.compose"));
        }
    }
}
