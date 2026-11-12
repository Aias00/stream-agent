package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.streamagent.domain.admin.*;
import org.streamagent.gateway.admin.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Flux;

import java.net.InetSocketAddress;
import java.nio.file.*;

class AlertsHttpTest {
    static final String TOKEN = "fixture-only-alert-token-01234567890123456789";
    static final String PATH = "/internal/alerts/alertmanager";
    @TempDir Path temp;
    final DatabaseTasks tasks = new DatabaseTasks();

    @org.junit.jupiter.api.AfterEach
    void closeTasks() {
        tasks.close();
    }

    AlertSettings settings(String file, boolean remote) {
        return new AlertSettings(file, remote, 1024, 2, 30, 2);
    }

    WebTestClient webhook(
            AlertSettings settings, AlertEvents events, DatabaseTasks tasks, String remote) {
        return WebTestClient.bindToController(new AlertWebhookController(settings, events, tasks))
                .webFilter(
                        (exchange, chain) ->
                                chain.filter(
                                        exchange.mutate()
                                                .request(
                                                        new ServerHttpRequestDecorator(
                                                                exchange.getRequest()) {
                                                            @Override
                                                            public InetSocketAddress
                                                                    getRemoteAddress() {
                                                                return new InetSocketAddress(
                                                                        remote, 12345);
                                                            }
                                                        })
                                                .build()))
                .build();
    }

    Path token() throws Exception {
        var file = temp.resolve("token");
        Files.writeString(file, TOKEN + "\n");
        return file;
    }

    byte[] body() {
        return AlertEventsTest.raw(
                AlertEventsTest.payload(
                        "0123456789abcdef", "firing", System.currentTimeMillis(), "record"));
    }

    @Test
    void disabledAndMissingOrWrongBearerAndNonLoopbackAreRejectedBeforeBodyRead() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var events = AlertEventsTest.events(f);
            String file = token().toString();
            byte[] firing = body();
            webhook(settings("", false), events, tasks, "127.0.0.1")
                    .post()
                    .uri(PATH)
                    .exchange()
                    .expectStatus()
                    .isNotFound();
            var client = webhook(settings(file, false), events, tasks, "127.0.0.1");
            client.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(firing)
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            client.post()
                    .uri(PATH)
                    .headers(h -> h.setBearerAuth("wrong-token"))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(firing)
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            webhook(settings(file, false), events, tasks, "192.0.2.10")
                    .post()
                    .uri(PATH)
                    .headers(
                            h -> {
                                h.setBearerAuth(TOKEN);
                                h.set("X-Forwarded-For", "127.0.0.1");
                            })
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(firing)
                    .exchange()
                    .expectStatus()
                    .isForbidden();
            client.post()
                    .uri(PATH)
                    .headers(h -> h.setBearerAuth(TOKEN))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(firing)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.accepted")
                    .isEqualTo(1);
            webhook(settings(file, true), events, tasks, "192.0.2.10")
                    .post()
                    .uri(PATH)
                    .headers(h -> h.setBearerAuth(TOKEN))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(firing)
                    .exchange()
                    .expectStatus()
                    .isOk();
            webhook(settings(file, false), events, tasks, "::1")
                    .post()
                    .uri(PATH)
                    .headers(h -> h.setBearerAuth(TOKEN))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(firing)
                    .exchange()
                    .expectStatus()
                    .isOk();
            assertEquals(1, events.list("all", "all", "", "", "", 10).items().size());
        }
    }

    @Test
    void tokenFileFailsClosedAndSupportsRotation() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var file = token();
            var client =
                    webhook(
                            settings(file.toString(), false),
                            AlertEventsTest.events(f),
                            tasks,
                            "127.0.0.1");
            Files.delete(file);
            client.post()
                    .uri(PATH)
                    .headers(h -> h.setBearerAuth(TOKEN))
                    .exchange()
                    .expectStatus()
                    .isEqualTo(503);
            Files.writeString(file, "short");
            client.post()
                    .uri(PATH)
                    .headers(h -> h.setBearerAuth("short"))
                    .exchange()
                    .expectStatus()
                    .isEqualTo(503);
            String rotated = TOKEN + "-rotated";
            Files.writeString(file, rotated);
            client.post()
                    .uri(PATH)
                    .headers(h -> h.setBearerAuth(TOKEN))
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            client.post()
                    .uri(PATH)
                    .headers(h -> h.setBearerAuth(rotated))
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body())
                    .exchange()
                    .expectStatus()
                    .isOk();
        }
    }

    @Test
    void limitsKnownAndChunkedBodiesAndRejectsMalformedJsonAndWrongMediaType() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var client =
                    webhook(
                                    settings(token().toString(), false),
                                    AlertEventsTest.events(f),
                                    tasks,
                                    "127.0.0.1")
                            .mutate()
                            .defaultHeader("Authorization", "Bearer " + TOKEN)
                            .build();
            client.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(" ".repeat(1025))
                    .exchange()
                    .expectStatus()
                    .isEqualTo(413);
            client.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(
                            Flux.range(0, 3)
                                    .map(
                                            i ->
                                                    DefaultDataBufferFactory.sharedInstance.wrap(
                                                            new byte[512])),
                            org.springframework.core.io.buffer.DataBuffer.class)
                    .exchange()
                    .expectStatus()
                    .isEqualTo(413);
            client.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{} {}")
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            client.post()
                    .uri(PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            client.post()
                    .uri(PATH)
                    .contentType(MediaType.TEXT_PLAIN)
                    .bodyValue("{}")
                    .exchange()
                    .expectStatus()
                    .isEqualTo(415);
        }
    }

    @Test
    void adminSessionProtectsReadOnlyListingSummaryFiltersAndPagination() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var events = AlertEventsTest.events(f);
            long start = System.currentTimeMillis() - 100000;
            for (int i = 0; i < 3; i++)
                events.ingest(
                        AlertEventsTest.raw(
                                AlertEventsTest.payload(
                                        String.format("%016x", i),
                                        i == 0 ? "resolved" : "firing",
                                        start + i,
                                        i == 2 ? "record" : "human")));
            var security =
                    AdminConsoleSecurityTest.security(
                            f, true, AdminConsoleSecurityTest.KEY, false, "");
            var client =
                    WebTestClient.bindToController(new AlertsController(security, events, tasks))
                            .build();
            String root = "/api/admin/console/alerts";
            client.get().uri(root).exchange().expectStatus().isUnauthorized();
            client.get().uri(root + "/summary").exchange().expectStatus().isUnauthorized();
            client.get()
                    .uri(root)
                    .headers(h -> h.setBearerAuth(TOKEN))
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            var session =
                    security.login(
                            AdminConsoleSecurityTest.login(AdminConsoleSecurityTest.BASE),
                            AdminConsoleSecurityTest.KEY);
            client =
                    client.mutate()
                            .defaultCookie(AdminSecurity.COOKIE, session.cookie().getValue())
                            .build();
            client.get()
                    .uri(root + "?notify=record&status=firing&alertname=AgentTaskFailures")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectHeader()
                    .valueEquals("Cache-Control", "no-store")
                    .expectBody()
                    .jsonPath("$.items.length()")
                    .isEqualTo(1)
                    .jsonPath("$.items[0].notify")
                    .isEqualTo("record")
                    .jsonPath("$.items[0].labels.secret")
                    .doesNotExist();
            client.get()
                    .uri(root + "?notify=human&status=resolved")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items.length()")
                    .isEqualTo(1);
            client.get()
                    .uri(root + "?since=2099-01-01T00:00:00Z")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items.length()")
                    .isEqualTo(0);
            var first =
                    client.get()
                            .uri(root + "?limit=2")
                            .exchange()
                            .expectStatus()
                            .isOk()
                            .expectBody(AlertEvents.Page.class)
                            .returnResult()
                            .getResponseBody();
            assertNotNull(first.nextCursor());
            var second =
                    client.get()
                            .uri(root + "?limit=2&cursor=" + first.nextCursor())
                            .exchange()
                            .expectStatus()
                            .isOk()
                            .expectBody(AlertEvents.Page.class)
                            .returnResult()
                            .getResponseBody();
            assertEquals(1, second.items().size());
            assertNull(second.nextCursor());
            assertTrue(
                    first.items().stream()
                            .noneMatch(e -> e.id().equals(second.items().getFirst().id())));
            for (String bad :
                    new String[] {
                        "notify=invalid",
                        "status=invalid",
                        "since=no-date",
                        "cursor=broken",
                        "limit=101"
                    }) client.get().uri(root + "?" + bad).exchange().expectStatus().isBadRequest();
            client.get()
                    .uri(root + "/summary")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items[0].last24h")
                    .isEqualTo(3)
                    .jsonPath("$.items[0].currentlyFiring")
                    .isEqualTo(2);
            client.post().uri(root).exchange().expectStatus().isEqualTo(405);
            security.logout(
                    AdminConsoleSecurityTest.request(
                            session.cookie().getValue(),
                            session.session().csrfToken(),
                            AdminConsoleSecurityTest.BASE));
            client.get().uri(root).exchange().expectStatus().isUnauthorized();
        }
    }
}
