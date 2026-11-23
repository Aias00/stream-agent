package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.api.ApiTransport;
import org.streamagent.infrastructure.transport.LoginOriginPolicy;

import java.net.InetSocketAddress;

/** Same compiled tests execute against java and runtime product assemblies. */
class DeployedRoleSecurityCompatibilityTest {
    MockServerHttpRequest request(String url, String peer) {
        return MockServerHttpRequest.get(url)
                .remoteAddress(new InetSocketAddress(peer, 12345))
                .header("X-Forwarded-For", "127.0.0.1")
                .build();
    }

    @Test
    void gatewayOnlyTrustedBrowserAuthorityStillRequiresLocalPeer() {
        var logins = mock(UserLogins.class);
        when(logins.enabled()).thenReturn(true);
        when(logins.settings())
                .thenReturn(
                        new UserLoginSettings(
                                true,
                                true,
                                "https://public.fixture",
                                900000,
                                28800000,
                                4,
                                12,
                                120));
        var security =
                new UnifiedBrowserSecurity(
                        logins, mock(PlatformAuthorities.class), new LoginOriginPolicy(""), true);
        boolean gateway = "java".equals(System.getProperty("deployed.test.role"));
        if (gateway)
            ReflectionTestUtils.setField(
                    security, "trustedHttpOrigins", "http://console.fixture:18080");
        var trusted =
                request("http://console.fixture:18080/api/admin/console/overview", "127.0.0.1");
        if (gateway)
            assertDoesNotThrow(() -> ReflectionTestUtils.invokeMethod(security, "secure", trusted));
        else
            assertThrows(
                    UserLogins.Rejected.class,
                    () -> ReflectionTestUtils.invokeMethod(security, "secure", trusted));
        assertThrows(
                UserLogins.Rejected.class,
                () ->
                        ReflectionTestUtils.invokeMethod(
                                security,
                                "secure",
                                request(
                                        "http://console.fixture:18080/api/admin/console/overview",
                                        "203.0.113.1")));
        assertThrows(
                UserLogins.Rejected.class,
                () ->
                        ReflectionTestUtils.invokeMethod(
                                security,
                                "secure",
                                request(
                                        "http://console.fixture:18081/api/admin/console/overview",
                                        "127.0.0.1")));
        assertDoesNotThrow(
                () ->
                        ReflectionTestUtils.invokeMethod(
                                security,
                                "secure",
                                request(
                                        "http://localhost:18080/api/admin/console/overview",
                                        "127.0.0.1")));
    }

    @Test
    void runtimeRoleDoesNotRegisterGatewayTransport() {
        for (String role : new String[] {"runtime", "runtime-worker", "worker"}) {
            new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                    .withUserConfiguration(ApiTransport.class)
                    .withPropertyValues("agent.deployment.role=" + role)
                    .run(
                            context ->
                                    assertEquals(
                                            0, context.getBeansOfType(ApiTransport.class).size()));
        }
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withUserConfiguration(ApiTransport.class)
                .withPropertyValues("agent.deployment.role=gateway")
                .run(context -> assertEquals(1, context.getBeansOfType(ApiTransport.class).size()));
    }

    @Test
    void transportExceptionIsGatewayScopedAndCannotAuthorizeBusinessHttp() {
        var transport = new ApiTransport(false);
        ReflectionTestUtils.setField(
                transport, "trustedHttpOrigins", "http://console.fixture:18080");
        assertDoesNotThrow(
                () ->
                        transport.require(
                                request(
                                        "http://console.fixture:18080/api/admin/console/overview",
                                        "127.0.0.1")));
        assertThrows(
                ApiProblem.class,
                () ->
                        transport.require(
                                request("http://console.fixture:18080/api/v1/tasks", "127.0.0.1")));
        assertThrows(
                ApiProblem.class,
                () ->
                        transport.require(
                                request(
                                        "http://console.fixture:18080/api/admin/console/overview",
                                        "203.0.113.1")));
        assertEquals(
                "gateway",
                ApiTransport.class
                        .getAnnotation(org.streamagent.bootstrap.deployment.EnabledRole.class)
                        .value());
    }
}
