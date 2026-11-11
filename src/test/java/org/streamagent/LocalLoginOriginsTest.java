package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.security.*;

import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.Callable;

class LocalLoginOriginsTest {
    MockServerHttpRequest request(String url, String origin, String peer) {
        return MockServerHttpRequest.post(url)
                .header("Origin", origin)
                .header("Sec-Fetch-Site", "same-origin")
                .remoteAddress(new InetSocketAddress(peer, 32100))
                .build();
    }

    @Test
    void onlyExplicitSameOriginLoopbackRequestsAreAllowed() {
        var origins =
                new org.streamagent.infrastructure.transport.LoopbackOrigins(
                        "http://127.0.0.1:18080,http://localhost:18080");
        assertTrue(
                origins.allows(
                        request(
                                "http://127.0.0.1:18080/api/login/password",
                                "http://127.0.0.1:18080",
                                "127.0.0.1")));
        assertTrue(
                origins.allows(
                        request(
                                "http://localhost:18080/api/login/password",
                                "http://localhost:18080",
                                "127.0.0.1")));
        assertFalse(
                origins.allows(
                        request(
                                "https://agent.example/api/login/password",
                                "http://127.0.0.1:18080",
                                "127.0.0.1")));
        assertFalse(
                origins.allows(
                        request(
                                "http://127.0.0.1:18080/api/login/password",
                                "http://127.0.0.1:18080",
                                "203.0.113.1")));
        assertFalse(
                new org.streamagent.infrastructure.transport.LoopbackOrigins("")
                        .allows(
                                request(
                                        "http://127.0.0.1:18080/api/login/password",
                                        "http://127.0.0.1:18080",
                                        "127.0.0.1")));
        for (String invalid :
                new String[] {
                    "http://0.0.0.0:18080",
                    "http://100.115.150.8:18080",
                    "http://evil.example:18080",
                    "http://localhost:18080/path",
                    "http://localhost:18080?x=1"
                })
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new org.streamagent.infrastructure.transport.LoopbackOrigins(invalid));
    }

    @Test
    void tailscaleRequiresExplicitOriginAndRealTailnetOrLoopbackPeer() {
        String base = "http://100.115.150.8:18080";
        var origins =
                new org.streamagent.infrastructure.transport.LoopbackOrigins(
                        "http://localhost:18080", base);
        assertTrue(origins.allows(request(base + "/api/login/password", base, "100.64.0.2")));
        assertTrue(origins.allows(request(base + "/api/login/password", base, "127.0.0.1")));
        assertFalse(origins.allows(request(base + "/api/login/password", base, "192.168.1.2")));
        assertFalse(origins.allows(request(base + "/api/login/password", base, "203.0.113.1")));
        assertFalse(origins.allows(request(base + "/api/login/password", base, "100.128.0.2")));
        assertFalse(
                origins.allows(
                        request(
                                base + "/api/login/password",
                                "http://100.115.150.8:18081",
                                "100.64.0.2")));
        assertFalse(
                origins.allows(
                        request("http://localhost:18080/api/login/password", base, "100.64.0.2")));
        assertFalse(
                new org.streamagent.infrastructure.transport.LoopbackOrigins("")
                        .allows(request(base + "/api/login/password", base, "100.64.0.2")));
        var spoof =
                MockServerHttpRequest.post(base + "/api/login/password")
                        .header("Origin", base)
                        .header("X-Forwarded-For", "100.64.0.2")
                        .remoteAddress(new InetSocketAddress("203.0.113.1", 32100))
                        .build();
        assertFalse(origins.allows(spoof));
        for (String invalid :
                new String[] {
                    "http://100.63.0.1:18080",
                    "http://100.128.0.1:18080",
                    "http://100.115.256.1:18080",
                    "http://evil.example:18080",
                    "http://100.115.150.8:18080/path",
                    "http://100.115.150.8:18080?x=1"
                })
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new org.streamagent.infrastructure.transport.LoopbackOrigins(
                                    "", invalid));
    }

    @Test
    void pageOriginNeedsNoWhitelistButRejectsCrossOriginAndOpaqueRequests() {
        for (String base :
                new String[] {
                    "http://192.168.1.10:18080",
                    "http://100.115.150.8:18080",
                    "http://localhost:18888",
                    "https://new-agent.example"
                }) {
            assertTrue(
                    org.streamagent.infrastructure.transport.PageLoginOrigins.matches(
                            request(base + "/api/login/password", base, "203.0.113.1")));
            assertFalse(
                    org.streamagent.infrastructure.transport.PageLoginOrigins.matches(
                            request(
                                    base + "/api/login/password",
                                    "https://attacker.example",
                                    "203.0.113.1")));
            assertFalse(
                    org.streamagent.infrastructure.transport.PageLoginOrigins.matches(
                            request(base + "/api/login/password", "null", "203.0.113.1")));
        }
        assertFalse(
                org.streamagent.infrastructure.transport.PageLoginOrigins.matches(
                        MockServerHttpRequest.post("http://localhost:18080/api/login/password")
                                .build()));
        assertFalse(
                org.streamagent.infrastructure.transport.PageLoginOrigins.matches(
                        MockServerHttpRequest.post("http://localhost:18080/api/login/password")
                                .header(
                                        "Origin",
                                        "http://localhost:18080",
                                        "http://localhost:18080")
                                .build()));
    }

    @Test
    void localCookieIsUsableButPublicCookieRemainsSecureAndForeignOriginsAreDenied() {
        var logins = mock(UserLogins.class);
        var tasks = mock(DatabaseTasks.class);
        when(logins.enabled()).thenReturn(true);
        when(logins.settings())
                .thenReturn(
                        new UserLoginSettings(
                                true, true, "https://agent.example", 900000, 28800000, 4, 12, 120));
        when(tasks.call(any()))
                .thenAnswer(
                        invocation -> Mono.fromCallable((Callable<?>) invocation.getArgument(0)));
        when(logins.password(any(), any(), any(), any(), any()))
                .thenReturn(
                        new UserLogins.Issued(Map.of("accessToken", "test-token"), "test-cookie"));
        var controller = new UserLoginController(logins, tasks);
        ReflectionTestUtils.setField(
                controller, "localOrigins", new LocalLoginOrigins("http://127.0.0.1:18080"));
        var credentials = new UserLoginController.Credentials("local", "user", "password", null);
        var local =
                request(
                        "http://127.0.0.1:18080/api/login/password",
                        "http://127.0.0.1:18080",
                        "127.0.0.1");
        String cookie =
                controller.password(local, credentials).block().getHeaders().getFirst("Set-Cookie");
        assertTrue(cookie.contains("HttpOnly"));
        assertFalse(cookie.contains("Secure"));
        var publicRequest =
                request(
                        "https://agent.example/api/login/password",
                        "https://agent.example",
                        "127.0.0.1");
        assertTrue(
                controller
                        .password(publicRequest, credentials)
                        .block()
                        .getHeaders()
                        .getFirst("Set-Cookie")
                        .contains("Secure"));
        assertThrows(
                UserLogins.Rejected.class,
                () ->
                        controller.password(
                                request(
                                        "http://127.0.0.1:18080/api/login/password",
                                        "http://evil.example",
                                        "127.0.0.1"),
                                credentials));
        assertFalse(
                controller
                        .password(
                                request(
                                        "http://127.0.0.1:18081/api/login/password",
                                        "http://127.0.0.1:18081",
                                        "127.0.0.1"),
                                credentials)
                        .block()
                        .getHeaders()
                        .getFirst("Set-Cookie")
                        .contains("Secure"));
    }

    @Test
    void oidcRequiresTheConfiguredPublicOriginIncludingForHttpDevelopment() {
        var logins = mock(UserLogins.class);
        var tasks = mock(DatabaseTasks.class);
        var oidc = mock(OidcLogin.class);
        when(logins.enabled()).thenReturn(true);
        when(logins.settings())
                .thenReturn(
                        new UserLoginSettings(
                                true,
                                false,
                                "http://localhost:18888",
                                900000,
                                28800000,
                                4,
                                12,
                                120));
        when(tasks.call(any()))
                .thenAnswer(
                        invocation -> Mono.fromCallable((Callable<?>) invocation.getArgument(0)));
        when(oidc.start(eq("team"), isNull(), anyString()))
                .thenReturn(new OidcLogin.Started("https://idp.example/authorize", "flow-cookie"));
        var controller = new UserLoginController(logins, tasks);
        ReflectionTestUtils.setField(controller, "localOrigins", new LocalLoginOrigins(""));
        ReflectionTestUtils.setField(controller, "oidc", oidc);
        var body = new UserLoginController.SsoStart("team", null);
        assertEquals(
                "https://idp.example/authorize",
                controller
                        .oidcStart(
                                request(
                                        "http://localhost:18888/api/login/oidc/start",
                                        "http://localhost:18888",
                                        "127.0.0.1"),
                                body)
                        .block()
                        .getBody()
                        .get("authorizationUrl"));
        var rejected =
                assertThrows(
                        UserLogins.Rejected.class,
                        () ->
                                controller
                                        .oidcStart(
                                                request(
                                                        "http://localhost:18889/api/login/oidc/start",
                                                        "http://localhost:18889",
                                                        "127.0.0.1"),
                                                body)
                                        .block());
        assertEquals(403, rejected.status);
        verify(oidc, times(1)).start(eq("team"), isNull(), anyString());
    }
}
