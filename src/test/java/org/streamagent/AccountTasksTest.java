package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.security.AccountTasks;

import java.util.*;

class AccountTasksTest {
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> rows(Map<String, Object> p) {
        return (List<Map<String, Object>>) p.get("items");
    }

    @Test
    void tasksAreOwnedFilteredPagedAndExcludeApplicationSubjects() throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            var service = new AccountTasks(x.f.db, x.security, x.history);
            String alice = x.token("tenant", "alice"), bob = x.token("tenant", "bob");
            var a = x.create(alice);
            var b = x.create(bob);
            var api = x.create(alice);
            x.f.db.update(
                    "UPDATE agent_session SET execution_kind='API' WHERE session_id=?",
                    api.session_id());
            var binding =
                    x.f.store.attach(a.session_id(), a.resume_token(), a.client_stream_id(), 0);
            for (int i = 1; i <= 5; i++)
                x.f.store.accept(binding, DurableStoreTest.command(i, "message " + i));
            var other = x.f.store.attach(b.session_id(), b.resume_token(), b.client_stream_id(), 0);
            x.f.store.accept(other, DurableStoreTest.command(1, "private other"));
            var input =
                    x.f.store.attach(
                            api.session_id(), api.resume_token(), api.client_stream_id(), 0);
            x.f.store.accept(input, DurableStoreTest.command(1, "private app"));
            var seen = new HashSet<String>();
            String cursor = "";
            do {
                var page = service.list(alice, 2, cursor, "ALL");
                for (var row : rows(page)) {
                    assertTrue(seen.add((String) row.get("run_id")));
                    assertEquals(a.session_id(), row.get("session_id"));
                }
                cursor = (String) page.get("next_cursor");
            } while (!cursor.isEmpty());
            assertEquals(5, seen.size());
            assertEquals(1, rows(service.list(alice, 30, "", "ACTIVE")).size());
            assertEquals(1, rows(service.list(bob, 30, "", "ALL")).size());
            assertThrows(
                    IllegalArgumentException.class, () -> service.list(alice, 1000, "", "ALL"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> service.list(alice, 30, "", "ALL' OR 1=1"));
        }
    }

    @Test
    void taskDetailActionsAreScopedToTheExactRunAndState() throws Exception {
        var database = new org.streamagent.gateway.http.DatabaseTasks();
        try (var x = new AccountConversationsTest.Fixture()) {
            var alice = x.token("tenant", "alice");
            var bob = x.token("tenant", "bob");
            var c = x.create(alice);
            var b = x.f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var accepted = x.f.store.accept(b, DurableStoreTest.command(1, "detail input"));
            var api =
                    new org.streamagent.gateway.security.AccountConversationReads(
                            x.history, database, x.security, null, x.f.store, null, null, null);
            var detail =
                    (Map<?, ?>)
                            api.run(alice, c.session_id(), accepted.runId(), "task", 0, 100)
                                    .block();
            assertEquals("detail input", detail.get("input"));
            assertTrue(((List<?>) detail.get("actions")).contains("stop"));
            assertFalse(((List<?>) detail.get("actions")).contains("retry"));
            assertThrows(
                    Exception.class,
                    () -> api.run(bob, c.session_id(), accepted.runId(), "task", 0, 100).block());
            assertThrows(
                    Exception.class,
                    () ->
                            api.run(
                                            alice,
                                            c.session_id(),
                                            UUID.randomUUID().toString(),
                                            "task",
                                            0,
                                            100)
                                    .block());
            x.f.store.cancelApiTask(c.session_id(), accepted.runId());
            detail =
                    (Map<?, ?>)
                            api.run(alice, c.session_id(), accepted.runId(), "task", 0, 100)
                                    .block();
            assertTrue(((List<?>) detail.get("actions")).contains("retry"));
            assertFalse(((List<?>) detail.get("actions")).contains("stop"));
        } finally {
            database.close();
        }
    }

    @Test
    void gapsHttpAcceptsDefaultClarifySource() throws Exception {
        var database = new org.streamagent.gateway.http.DatabaseTasks();
        try (var x = new CapabilityGapsTest.Fixture("h2")) {
            var client =
                    org.springframework.test.web.reactive.server.WebTestClient.bindToController(
                                    new org.streamagent.gateway.security.AccountTasksController(
                                            null, database, null, x.service(true, 604800000, 50)))
                            .build()
                            .mutate()
                            .defaultHeader("Authorization", x.token("alice"))
                            .build();
            String root = "/api/account/tasks/gaps";
            client.post()
                    .uri(root)
                    .bodyValue(Map.of("text", "default clarification", "source", "DEFAULT"))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("OPEN")
                    .jsonPath("$.occurrences")
                    .isEqualTo(1);
            client.get()
                    .uri(root)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items[0].source")
                    .isEqualTo("DEFAULT")
                    .jsonPath("$.items[0].requirementText")
                    .isEqualTo("default clarification");
        } finally {
            database.close();
        }
    }

    @Test
    void gapsHttpUsesAccountIdentityAndReportsAllExpectedStatuses() throws Exception {
        var database = new org.streamagent.gateway.http.DatabaseTasks();
        try (var x = new CapabilityGapsTest.Fixture("h2")) {
            var controller =
                    new org.streamagent.gateway.security.AccountTasksController(
                            null, database, null, x.service(true, 604800000, 1));
            var client =
                    org.springframework.test.web.reactive.server.WebTestClient.bindToController(
                                    controller)
                            .build();
            String root = "/api/account/tasks/gaps", alice = x.token("alice"), bob = x.token("bob");
            client.get()
                    .uri(root)
                    .exchange()
                    .expectStatus()
                    .isUnauthorized()
                    .expectBody()
                    .jsonPath("$.error")
                    .isEqualTo("account_required");
            client.post()
                    .uri(root)
                    .bodyValue(Map.of("text", "ok", "source", "NONE"))
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            client.get()
                    .uri(root)
                    .header("Authorization", "Bearer invalid")
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            var authed = client.mutate().defaultHeader("Authorization", alice).build();
            authed.post()
                    .uri(root)
                    .bodyValue(Map.of("text", "request", "source", "NONE"))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("OPEN")
                    .jsonPath("$.occurrences")
                    .isEqualTo(1);
            authed.post()
                    .uri(root)
                    .bodyValue(Map.of("text", "request", "source", "NONE"))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.occurrences")
                    .isEqualTo(2);
            authed.get()
                    .uri(root)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectHeader()
                    .valueEquals("Cache-Control", "no-store")
                    .expectBody()
                    .jsonPath("$.items[0].requirementText")
                    .isEqualTo("request");
            client.get()
                    .uri(root)
                    .header("Authorization", bob)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.items.length()")
                    .isEqualTo(0);
            authed.post()
                    .uri(root)
                    .bodyValue(Map.of("text", "next", "source", "NONE"))
                    .exchange()
                    .expectStatus()
                    .isEqualTo(429)
                    .expectBody()
                    .jsonPath("$.error")
                    .isEqualTo("capability_gap_limit");
            authed.post()
                    .uri(root)
                    .bodyValue(Map.of("text", "", "source", "NONE"))
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            authed.post()
                    .uri(root)
                    .bodyValue(Map.of("text", "ok", "source", "invalid"))
                    .exchange()
                    .expectStatus()
                    .isBadRequest();
            authed.get().uri(root + "?limit=0").exchange().expectStatus().isBadRequest();
            authed.get()
                    .uri(root + "?limit=bad")
                    .exchange()
                    .expectStatus()
                    .isBadRequest()
                    .expectBody()
                    .jsonPath("$.error")
                    .exists();
            client =
                    org.springframework.test.web.reactive.server.WebTestClient.bindToController(
                                    new org.streamagent.gateway.security.AccountTasksController(
                                            null, database, null, x.service(false, 604800000, 1)))
                            .build();
            authed = client.mutate().defaultHeader("Authorization", alice).build();
            for (var c : List.of(client, authed)) {
                c.get()
                        .uri(root)
                        .exchange()
                        .expectStatus()
                        .isNotFound()
                        .expectBody()
                        .jsonPath("$.error")
                        .isEqualTo("capability_gaps_disabled");
                c.post()
                        .uri(root)
                        .bodyValue(Map.of("text", "request", "source", "NONE"))
                        .exchange()
                        .expectStatus()
                        .isNotFound();
            }
        } finally {
            database.close();
        }
    }
}
