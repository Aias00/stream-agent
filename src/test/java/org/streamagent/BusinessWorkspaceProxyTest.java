package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.streamagent.gateway.http.BusinessWorkspaceProxy;

import java.nio.file.*;

class BusinessWorkspaceProxyTest {
    @Test
    void bridgeRequiresPlatformAuthentication() throws Exception {
        var file = Files.createTempFile("business-bridge", ".json");
        try {
            Files.writeString(
                    file,
                    "[{\"id\":\"review\",\"url\":\"http://127.0.0.1:1/reviews\",\"origin\":\"http://localhost\",\"bridgeKey\":\""
                            + "b".repeat(43)
                            + "\"}]");
            var proxy = new BusinessWorkspaceProxy(file.toString(), "", ApiPlatformTest.JSON);
            var admin = org.mockito.Mockito.mock(org.streamagent.domain.admin.AdminSecurity.class);
            org.mockito.Mockito.when(
                            admin.authenticate(
                                    org.mockito.ArgumentMatchers.any(),
                                    org.mockito.ArgumentMatchers.eq(false)))
                    .thenThrow(
                            new org.streamagent.domain.admin.AdminSecurity.Rejected(
                                    org.springframework.http.HttpStatus.UNAUTHORIZED,
                                    "admin_session_required"));
            org.springframework.test.util.ReflectionTestUtils.setField(proxy, "admin", admin);
            var exchange =
                    MockServerWebExchange.from(
                            MockServerHttpRequest.get(
                                    "http://localhost/business-apps/review/api/session"));
            var error =
                    assertThrows(
                            org.springframework.web.server.ResponseStatusException.class,
                            () -> proxy.proxy("review", exchange).block());
            assertEquals(401, error.getStatusCode().value());
        } finally {
            Files.delete(file);
        }
    }

    @Test
    void unregisteredAndRemoteTargetsAreRejected() throws Exception {
        var file = Files.createTempFile("business-targets", ".json");
        try {
            Files.writeString(
                    file,
                    "[{\"id\":\"review\",\"url\":\"http://evil.test/reviews\",\"origin\":\"https://agent.test\"}]");
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new BusinessWorkspaceProxy(file.toString(), "", ApiPlatformTest.JSON));
            var empty = new BusinessWorkspaceProxy("", "", ApiPlatformTest.JSON);
            assertThrows(
                    org.springframework.web.server.ResponseStatusException.class,
                    () ->
                            empty.proxy(
                                    "review",
                                    MockServerWebExchange.from(
                                            MockServerHttpRequest.get(
                                                    "http://localhost/business-apps/review/api/items"))));
        } finally {
            Files.delete(file);
        }
    }

    @Test
    void proxyPreservesBodyAndBusinessCsrfAndScopesCookie() throws Exception {
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        server.createContext(
                "/reviews/api/login",
                ex -> {
                    calls.incrementAndGet();
                    try {
                        assertEquals(
                                "https://agent.test", ex.getRequestHeaders().getFirst("Origin"));
                        assertEquals("proof", ex.getRequestHeaders().getFirst("X-CSRF-Token"));
                        assertEquals("{}", new String(ex.getRequestBody().readAllBytes()));
                        ex.getResponseHeaders()
                                .add(
                                        "Set-Cookie",
                                        "business=opaque; Path=/reviews; HttpOnly; Secure;"
                                                + " SameSite=Strict");
                        ex.getResponseHeaders().add("Content-Type", "application/json");
                        byte[] b = "{\"csrf\":\"proof\"}".getBytes();
                        ex.sendResponseHeaders(200, b.length);
                        ex.getResponseBody().write(b);
                    } finally {
                        ex.close();
                    }
                });
        server.start();
        var file = Files.createTempFile("business-targets", ".json");
        try {
            Files.writeString(
                    file,
                    "[{\"id\":\"review\",\"url\":\"http://127.0.0.1:"
                            + server.getAddress().getPort()
                            + "/reviews\",\"origin\":\"https://agent.test\"}]");
            var proxy =
                    new BusinessWorkspaceProxy(
                            file.toString(), "https://agent.test", ApiPlatformTest.JSON);
            var foreign =
                    MockServerWebExchange.from(
                            MockServerHttpRequest.post(
                                            "http://localhost/business-apps/review/api/login")
                                    .header("Origin", "https://evil.test")
                                    .contentLength(2)
                                    .body("{}"));
            assertThrows(
                    org.springframework.web.server.ResponseStatusException.class,
                    () -> proxy.proxy("review", foreign));
            assertEquals(0, calls.get());
            var exchange =
                    MockServerWebExchange.from(
                            MockServerHttpRequest.post(
                                            "http://localhost/business-apps/review/api/login")
                                    .header("Origin", "http://localhost")
                                    .header("X-CSRF-Token", "proof")
                                    .contentLength(2)
                                    .body("{}"));
            proxy.proxy("review", exchange).block(java.time.Duration.ofSeconds(5));
            assertEquals(1, calls.get());
            assertEquals("{\"csrf\":\"proof\"}", exchange.getResponse().getBodyAsString().block());
            String cookie = exchange.getResponse().getHeaders().getFirst("Set-Cookie");
            assertTrue(cookie.contains("Path=/business-apps/review"));
            assertFalse(cookie.contains("; Secure"));
        } finally {
            server.stop(0);
            Files.delete(file);
        }
    }
}
