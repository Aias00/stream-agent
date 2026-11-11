package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.integration.*;

import java.io.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class GmailDeliveryTest {
    static class Scenario implements AutoCloseable {
        final DurableStoreTest.Fixture f = new DurableStoreTest.Fixture("h2");
        final HttpClient http = mock(HttpClient.class);
        final AtomicInteger sends = new AtomicInteger();
        final AtomicReference<String> mime = new AtomicReference<>();
        boolean lose, aliasRevoked, settingsDenied;
        CountDownLatch entered, release;
        final GoogleGmail gmail;
        final GmailDelivery delivery;
        final org.streamagent.domain.security.UserLogins.LoginSession alice =
                GoogleGmailTest.user("alice");

        Scenario() throws Exception {
            when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                    .thenAnswer(
                            i -> {
                                HttpRequest r = i.getArgument(0);
                                if (r.uri().getPath().endsWith("/settings/sendAs")) {
                                    if (settingsDenied) {
                                        var denied =
                                                GoogleGmailTest.response(
                                                        "{\"error\":{\"errors\":[{\"reason\":\"insufficientPermissions\"}]}}");
                                        when(denied.statusCode()).thenReturn(403);
                                        return denied;
                                    }
                                    return GoogleGmailTest.response(
                                            "{\"sendAs\":[{\"sendAsEmail\":\"sender@example.org\",\"isPrimary\":true},{\"sendAsEmail\":\"alias@example.org\",\"verificationStatus\":\""
                                                    + (aliasRevoked ? "pending" : "accepted")
                                                    + "\"},{\"sendAsEmail\":\"unverified@example.org\",\"verificationStatus\":\"pending\"}]}");
                                }
                                if (r.uri().getPath().endsWith("/profile"))
                                    return GoogleGmailTest.response(
                                            "{\"emailAddress\":\"sender@example.org\"}");
                                if (r.uri().getPath().endsWith("/messages/send")) {
                                    sends.incrementAndGet();
                                    var buffers =
                                            reactor.adapter.JdkFlowAdapter.flowPublisherToFlux(
                                                            r.bodyPublisher().orElseThrow())
                                                    .collectList()
                                                    .block();
                                    var out = new ByteArrayOutputStream();
                                    for (var buffer : buffers) {
                                        byte[] b = new byte[buffer.remaining()];
                                        buffer.get(b);
                                        out.write(b);
                                    }
                                    mime.set(
                                            new String(
                                                    Base64.getUrlDecoder()
                                                            .decode(
                                                                    ApiPlatformTest.JSON
                                                                            .readTree(
                                                                                    out
                                                                                            .toByteArray())
                                                                            .path("raw")
                                                                            .asText()),
                                                    StandardCharsets.UTF_8));
                                    if (entered != null) {
                                        entered.countDown();
                                        if (!release.await(5, TimeUnit.SECONDS))
                                            throw new IOException();
                                    }
                                    if (lose) throw new IOException("private detail");
                                    return GoogleGmailTest.response(
                                            "{\"id\":\"message123\",\"threadId\":\"thread123\"}");
                                }
                                return GoogleGmailTest.response(
                                        "{\"scope\":\"https://www.googleapis.com/auth/gmail.compose\",\"refresh_token\":\"refresh\",\"access_token\":\"access\"}");
                            });
            gmail = GoogleGmailTest.service(f, http);
            gmail.complete(
                    alice,
                    GoogleGmailTest.state(
                            gmail.start(alice, "http://localhost:18080/api/login/google/callback")),
                    "code");
            delivery = new GmailDelivery(f.db, ApiPlatformTest.JSON, gmail);
        }

        GmailDelivery.Preview prepare() {
            return delivery.prepare(
                    alice,
                    "operation-12345678",
                    List.of("private@example.org"),
                    List.of("copy@example.org"),
                    "[VOTE] 中文",
                    "完整正文\n".repeat(10000));
        }

        @Override
        public void close() {
            f.close();
        }
    }

    @Test
    void preparationDoesNotSendAndConfirmationFreezesCompleteMail() throws Exception {
        try (var s = new Scenario()) {
            var p = s.prepare();
            assertEquals("sender@example.org", p.from());
            assertEquals(0, s.sends.get());
            assertEquals(p, s.prepare());
            assertFalse(
                    s.f.db
                            .queryForObject(
                                    "SELECT payload_cipher FROM agent_google_mail_delivery",
                                    String.class)
                            .contains("完整正文"));
            var receipt = s.delivery.sendConfirmed(s.alice, p.operationId(), p.confirmationToken());
            assertEquals("SENT", receipt.get("status"));
            assertEquals(
                    receipt,
                    s.delivery.sendConfirmed(s.alice, p.operationId(), p.confirmationToken()));
            assertEquals(1, s.sends.get());
            assertTrue(s.mime.get().contains("To: private@example.org\r\nCc: copy@example.org"));
            String body = s.mime.get().split("\r\n\r\n", 2)[1];
            assertEquals(
                    p.body(),
                    new String(Base64.getMimeDecoder().decode(body), StandardCharsets.UTF_8));
            assertEquals(
                    "",
                    s.f.db.queryForObject(
                            "SELECT payload_cipher FROM agent_google_mail_delivery", String.class));
            assertEquals("SENT", s.prepare().status());
        }
    }

    @Test
    void identityContentConfirmationAndHeadersAreValidated() throws Exception {
        try (var s = new Scenario()) {
            var p = s.prepare();
            assertEquals(
                    "gmail_confirmation_required",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.sendConfirmed(
                                                    s.alice, p.operationId(), "wrong"))
                            .code);
            assertEquals(
                    "gmail_delivery_not_found",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.sendConfirmed(
                                                    GoogleGmailTest.user("bob"),
                                                    p.operationId(),
                                                    p.confirmationToken()))
                            .code);
            assertEquals(
                    "gmail_operation_conflict",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.prepare(
                                                    s.alice,
                                                    p.operationId(),
                                                    p.to(),
                                                    p.cc(),
                                                    p.subject(),
                                                    "changed"))
                            .code);
            assertThrows(
                    GoogleGmail.Failure.class,
                    () ->
                            s.delivery.prepare(
                                    s.alice,
                                    "operation-inject123",
                                    List.of("a@example.org\r\nBcc: x@example.org"),
                                    List.of(),
                                    "Subject",
                                    "Body"));
            assertEquals(0, s.sends.get());
            s.f.db.update("UPDATE agent_google_mail_delivery SET expires_at=0");
            assertEquals(
                    "gmail_confirmation_expired",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.sendConfirmed(
                                                    s.alice,
                                                    p.operationId(),
                                                    p.confirmationToken()))
                            .code);
        }
    }

    @Test
    void lostSendReceiptNeverRepeatsProviderWrite() throws Exception {
        try (var s = new Scenario()) {
            var p = s.prepare();
            s.lose = true;
            assertEquals(
                    "gmail_send_outcome_unknown",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.sendConfirmed(
                                                    s.alice,
                                                    p.operationId(),
                                                    p.confirmationToken()))
                            .code);
            assertThrows(
                    GoogleGmail.Failure.class,
                    () ->
                            s.delivery.sendConfirmed(
                                    s.alice, p.operationId(), p.confirmationToken()));
            assertEquals(1, s.sends.get());
            assertEquals(
                    "STARTED",
                    s.f.db.queryForObject(
                            "SELECT status FROM agent_google_mail_delivery", String.class));
        }
    }

    @Test
    void concurrentConfirmationSendsOnlyOnce() throws Exception {
        try (var s = new Scenario();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var p = s.prepare();
            s.entered = new CountDownLatch(1);
            s.release = new CountDownLatch(1);
            var first =
                    pool.submit(
                            () ->
                                    s.delivery.sendConfirmed(
                                            s.alice, p.operationId(), p.confirmationToken()));
            assertTrue(s.entered.await(5, TimeUnit.SECONDS));
            try {
                assertThrows(
                        GoogleGmail.Failure.class,
                        () ->
                                s.delivery.sendConfirmed(
                                        s.alice, p.operationId(), p.confirmationToken()));
            } finally {
                s.release.countDown();
            }
            assertEquals("SENT", first.get(5, TimeUnit.SECONDS).get("status"));
            assertEquals(1, s.sends.get());
        }
    }

    @Test
    void disconnectPreventsPreparedMailFromSending() throws Exception {
        try (var s = new Scenario()) {
            var p = s.prepare();
            s.gmail.disconnect(s.alice);
            assertEquals(
                    "gmail_not_connected",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.sendConfirmed(
                                                    s.alice,
                                                    p.operationId(),
                                                    p.confirmationToken()))
                            .code);
            assertEquals(0, s.sends.get());
        }
    }

    @Test
    void verifiedAliasIsFrozenAndRecheckedBeforeSend() throws Exception {
        try (var s = new Scenario()) {
            var choices = s.delivery.senders(s.alice);
            assertEquals(
                    List.of("sender@example.org", "alias@example.org"),
                    choices.items().stream().map(GmailDelivery.Sender::email).toList());
            var p =
                    s.delivery.prepare(
                            s.alice,
                            "alias-operation123",
                            List.of("to@example.org"),
                            List.of(),
                            "Subject",
                            "Body",
                            "alias@example.org");
            assertEquals("alias@example.org", p.from());
            assertEquals(
                    "gmail_operation_conflict",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.prepare(
                                                    s.alice,
                                                    p.operationId(),
                                                    p.to(),
                                                    p.cc(),
                                                    p.subject(),
                                                    p.body(),
                                                    "sender@example.org"))
                            .code);
            s.aliasRevoked = true;
            assertEquals(
                    "gmail_sender_not_verified",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.sendConfirmed(
                                                    s.alice,
                                                    p.operationId(),
                                                    p.confirmationToken()))
                            .code);
            assertEquals(0, s.sends.get());
            assertEquals(
                    "PREPARED",
                    s.f.db.queryForObject(
                            "SELECT status FROM agent_google_mail_delivery", String.class));
            s.aliasRevoked = false;
            s.delivery.sendConfirmed(s.alice, p.operationId(), p.confirmationToken());
            assertTrue(s.mime.get().startsWith("From: alias@example.org\r\n"));
            assertEquals(1, s.sends.get());
        }
    }

    @Test
    void oldAuthorizationKeepsPrimarySenderButCannotUseAlias() throws Exception {
        try (var s = new Scenario()) {
            s.settingsDenied = true;
            assertTrue(s.delivery.senders(s.alice).requiresAuthorization());
            assertEquals(1, s.delivery.senders(s.alice).items().size());
            assertEquals(
                    "gmail_alias_permission_required",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.prepare(
                                                    s.alice,
                                                    "alias-operation123",
                                                    List.of("to@example.org"),
                                                    List.of(),
                                                    "Subject",
                                                    "Body",
                                                    "alias@example.org"))
                            .code);
            assertEquals("sender@example.org", s.prepare().from());
            assertEquals(0, s.sends.get());
        }
    }

    @Test
    void accountPreferencesUseCasAndNeverGrantAliasPermission() throws Exception {
        try (var s = new Scenario()) {
            assertEquals(0L, s.delivery.preferences(s.alice).get("revision"));
            var p = s.delivery.savePreferences(s.alice, "alias@example.org", 0);
            assertEquals(1L, p.get("revision"));
            assertEquals("alias@example.org", p.get("defaultSender"));
            assertEquals(
                    "", s.delivery.preferences(GoogleGmailTest.user("bob")).get("defaultSender"));
            assertEquals(
                    "gmail_preference_conflict",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () -> s.delivery.savePreferences(s.alice, "", 0))
                            .code);
            s.aliasRevoked = true;
            assertEquals(
                    "gmail_sender_not_verified",
                    assertThrows(
                                    GoogleGmail.Failure.class,
                                    () ->
                                            s.delivery.savePreferences(
                                                    s.alice, "alias@example.org", 1))
                            .code);
            assertEquals(1L, s.delivery.preferences(s.alice).get("revision"));
            var cleared = s.delivery.savePreferences(s.alice, "", 1);
            assertEquals("", cleared.get("defaultSender"));
            assertEquals(2L, cleared.get("revision"));
            assertEquals(0, s.sends.get());
            s.gmail.disconnect(s.alice);
            assertEquals(true, s.delivery.preferences(s.alice).get("stale"));
        }
    }

    @Test
    void historyIsAccountScopedAndDoesNotExposeFrozenContents() throws Exception {
        try (var s = new Scenario()) {
            var p = s.prepare();
            var history = s.delivery.history(s.alice, 30);
            assertTrue(history.toString().contains("PREPARED"));
            assertFalse(history.toString().contains(p.body()));
            assertFalse(history.toString().contains(p.confirmationToken()));
            assertFalse(history.toString().contains("private@example.org"));
            assertEquals(
                    List.of(), s.delivery.history(GoogleGmailTest.user("bob"), 30).get("items"));
            s.lose = true;
            assertThrows(
                    GoogleGmail.Failure.class,
                    () ->
                            s.delivery.sendConfirmed(
                                    s.alice, p.operationId(), p.confirmationToken()));
            assertTrue(s.delivery.history(s.alice, 30).toString().contains("UNKNOWN"));
            assertThrows(GoogleGmail.Failure.class, () -> s.delivery.history(s.alice, 51));
        }
    }
}
