package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpCookie;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.streamagent.domain.integration.GoogleGmail;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.security.GoogleGmailController;

class GoogleGmailControllerTest {
    @Test
    void draftsRequireSameOriginAndCsrfBeforeAnyProviderEffect() {
        var login = mock(UserLogins.class);
        var gmail = mock(GoogleGmail.class);
        var tasks = new DatabaseTasks();
        try {
            when(login.cookie("cookie"))
                    .thenReturn(
                            new UserLogins.LoginSession(
                                    "session",
                                    "csrf",
                                    "tenant",
                                    "alice",
                                    Long.MAX_VALUE,
                                    false,
                                    "Alice",
                                    true));
            var settings = mock(org.streamagent.domain.security.UserLoginSettings.class);
            when(settings.publicOrigin()).thenReturn("https://agent.example");
            when(login.settings()).thenReturn(settings);
            var controller = new GoogleGmailController(login, gmail, tasks);
            var body = new GoogleGmailController.Draft("operation-12345678", "Subject", "Body");
            var foreign =
                    MockServerHttpRequest.post("http://localhost:18080/api/login/google/drafts")
                            .cookie(new HttpCookie("stream_user_login", "cookie"))
                            .header("Origin", "https://foreign.test")
                            .header("X-CSRF-Token", "csrf")
                            .build();
            assertThrows(UserLogins.Rejected.class, () -> controller.draft(foreign, body).block());
            verifyNoInteractions(gmail);
            var missingProof =
                    MockServerHttpRequest.post("http://localhost:18080/api/login/google/drafts")
                            .cookie(new HttpCookie("stream_user_login", "cookie"))
                            .header("Origin", "http://localhost:18080")
                            .build();
            assertThrows(
                    UserLogins.Rejected.class, () -> controller.draft(missingProof, body).block());
            verifyNoInteractions(gmail);
            var valid =
                    MockServerHttpRequest.post("http://localhost:18080/api/login/google/drafts")
                            .cookie(new HttpCookie("stream_user_login", "cookie"))
                            .header("Origin", "http://localhost:18080")
                            .header("X-CSRF-Token", "csrf")
                            .build();
            controller.draft(valid, body).block();
            verify(gmail).draft(any(), eq(body.operationId()), eq("Subject"), eq("Body"));
        } finally {
            tasks.close();
        }
    }

    @Test
    void directSendRequiresOriginAndCsrfBeforeDelivery() {
        var login = mock(UserLogins.class);
        var gmail = mock(GoogleGmail.class);
        var delivery = mock(org.streamagent.domain.integration.GmailDelivery.class);
        var tasks = new DatabaseTasks();
        try {
            var settings = mock(org.streamagent.domain.security.UserLoginSettings.class);
            when(settings.publicOrigin()).thenReturn("https://agent.example");
            when(login.settings()).thenReturn(settings);
            when(login.cookie("cookie"))
                    .thenReturn(
                            new UserLogins.LoginSession(
                                    "session",
                                    "csrf",
                                    "tenant",
                                    "alice",
                                    Long.MAX_VALUE,
                                    false,
                                    "Alice",
                                    true));
            var controller = new GoogleGmailController(login, gmail, tasks);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    controller, "delivery", delivery);
            var bad =
                    MockServerHttpRequest.post(
                                    "http://localhost:18080/api/login/google/send/confirm")
                            .cookie(new HttpCookie("stream_user_login", "cookie"))
                            .header("Origin", "https://foreign.example")
                            .header("X-CSRF-Token", "csrf")
                            .build();
            assertThrows(
                    UserLogins.Rejected.class,
                    () ->
                            controller
                                    .confirm(
                                            bad,
                                            new GoogleGmailController.Confirmation(
                                                    "operation-12345678", "proof"))
                                    .block());
            verifyNoInteractions(delivery);
            var good =
                    MockServerHttpRequest.post(
                                    "http://localhost:18080/api/login/google/send/confirm")
                            .cookie(new HttpCookie("stream_user_login", "cookie"))
                            .header("Origin", "http://localhost:18080")
                            .header("X-CSRF-Token", "csrf")
                            .build();
            controller
                    .confirm(
                            good,
                            new GoogleGmailController.Confirmation("operation-12345678", "proof"))
                    .block();
            verify(delivery).sendConfirmed(any(), eq("operation-12345678"), eq("proof"));
        } finally {
            tasks.close();
        }
    }

    @Test
    void settingsRejectChangedAccountAndMissingCsrf() {
        var login = mock(UserLogins.class);
        var gmail = mock(GoogleGmail.class);
        var delivery = mock(org.streamagent.domain.integration.GmailDelivery.class);
        var tasks = new DatabaseTasks();
        try {
            var settings = mock(org.streamagent.domain.security.UserLoginSettings.class);
            when(settings.publicOrigin()).thenReturn("https://agent.example");
            when(login.settings()).thenReturn(settings);
            when(login.cookie("cookie"))
                    .thenReturn(
                            new UserLogins.LoginSession(
                                    "session",
                                    "csrf",
                                    "tenant",
                                    "alice",
                                    Long.MAX_VALUE,
                                    false,
                                    "Alice",
                                    true));
            var controller = new GoogleGmailController(login, gmail, tasks);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    controller, "delivery", delivery);
            var stale =
                    MockServerHttpRequest.get("http://localhost:18080/api/login/google/preferences")
                            .cookie(new HttpCookie("stream_user_login", "cookie"))
                            .header("X-Mail-Account", "other-account")
                            .build();
            assertThrows(UserLogins.Rejected.class, () -> controller.preferences(stale).block());
            var missing =
                    MockServerHttpRequest.post(
                                    "http://localhost:18080/api/login/google/preferences")
                            .cookie(new HttpCookie("stream_user_login", "cookie"))
                            .header("Origin", "http://localhost:18080")
                            .build();
            assertThrows(
                    UserLogins.Rejected.class,
                    () ->
                            controller
                                    .preferences(
                                            missing, new GoogleGmailController.Preference("", 0))
                                    .block());
            verifyNoInteractions(delivery);
        } finally {
            tasks.close();
        }
    }
}
