package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.OidcLogin;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.security.UserLoginController;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

class OidcLogoutMetricsTest {
    static final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final DatabaseTasks tasks = new DatabaseTasks(1, meters);
        final OidcLogin oidc = mock(OidcLogin.class);
        final UserLoginController controller =
                new UserLoginController(mock(UserLogins.class), tasks);

        Fixture() {
            ReflectionTestUtils.setField(controller, "oidc", oidc);
            ReflectionTestUtils.setField(
                    controller, "telemetry", new ExecutionTelemetry(Tracer.NOOP, meters));
        }

        int request(String body) {
            return controller
                    .backchannelLogout(
                            MockServerWebExchange.from(
                                    MockServerHttpRequest.post("/api/login/oidc/backchannel-logout")
                                            .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                                            .body(body)))
                    .block(Duration.ofSeconds(3))
                    .getStatusCode()
                    .value();
        }

        double count(String outcome) {
            return meters.get("agent.operations")
                    .tags("operation", "agent.oidc.backchannel.logout", "outcome", outcome)
                    .counter()
                    .count();
        }

        public void close() {
            tasks.close();
            meters.close();
        }
    }

    @Test
    void acceptedAndDuplicateAreCountedOnceWithoutIdentityOrTokenLabels() {
        try (var f = new Fixture()) {
            when(f.oidc.backchannelLogout(anyString())).thenReturn(true, false);
            assertEquals(200, f.request("logout_token=private-token"));
            assertEquals(200, f.request("logout_token=private-token"));
            assertEquals(1, f.count("accepted"));
            assertEquals(1, f.count("duplicate"));
            f.meters.getMeters().stream()
                    .filter(m -> m.getId().getName().equals("agent.operations"))
                    .forEach(
                            m -> {
                                assertEquals(
                                        Set.of("operation", "outcome"),
                                        m.getId().getTags().stream()
                                                .map(t -> t.getKey())
                                                .collect(java.util.stream.Collectors.toSet()));
                                assertFalse(m.getId().toString().contains("private-token"));
                            });
        }
    }

    @Test
    void failureCategoriesKeepProtocolResponsesAndDoNotCountSuccess() {
        var failures =
                List.of(
                        new UserLogins.Rejected(400, "invalid_logout_token"),
                        new UserLogins.Rejected(404, "oidc_logout_disabled"),
                        new UserLogins.Rejected(503, "login_busy"),
                        new UserLogins.Rejected(503, "oidc_logout_busy"),
                        new UserLogins.Rejected(503, "oidc_unavailable"),
                        new IllegalStateException("private database detail"));
        var outcomes = List.of("invalid", "disabled", "busy", "busy", "unavailable", "unavailable");
        for (int i = 0; i < failures.size(); i++)
            try (var f = new Fixture()) {
                when(f.oidc.backchannelLogout(anyString())).thenThrow(failures.get(i));
                assertEquals(i == 1 ? 404 : 400, f.request("logout_token=private-token"));
                assertEquals(1, f.count(outcomes.get(i)));
                assertNull(f.meters.find("agent.operations").tag("outcome", "accepted").counter());
            }
    }

    @Test
    void missingOrDuplicateFormValuesNeverInvokeVerification() {
        try (var f = new Fixture()) {
            assertEquals(400, f.request("unknown=value"));
            assertEquals(400, f.request("logout_token=a&logout_token=b"));
            verifyNoInteractions(f.oidc);
            assertEquals(2, f.count("invalid"));
        }
    }

    @Test
    void httpAdmissionSaturationIsBusyAndDoesNotReachTokenVerification() throws Exception {
        try (var f = new Fixture()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var held =
                    f.tasks
                            .call(
                                    () -> {
                                        entered.countDown();
                                        assertTrue(release.await(5, TimeUnit.SECONDS));
                                        return "done";
                                    })
                            .toFuture();
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertEquals(400, f.request("logout_token=private-token"));
                verifyNoInteractions(f.oidc);
                assertEquals(1, f.count("busy"));
            } finally {
                release.countDown();
                held.get(3, TimeUnit.SECONDS);
            }
        }
    }
}
