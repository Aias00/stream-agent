package org.streamagent;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.admin.CapabilityGapsController;
import org.streamagent.gateway.http.DatabaseTasks;

class CapabilityGapsHttpTest {
    @Test
    void adminAuthenticationReadOnlyListAndSummary() throws Exception {
        var tasks = new DatabaseTasks();
        try (var x = new CapabilityGapsTest.Fixture("h2")) {
            var gaps = x.service(true, 604800000, 50);
            gaps.create(x.token("alice"), "private requirement", null, "NONE");
            var security =
                    AdminConsoleSecurityTest.security(
                            x.f, true, AdminConsoleSecurityTest.KEY, false, "");
            var client =
                    WebTestClient.bindToController(
                                    new CapabilityGapsController(security, gaps, tasks))
                            .build();
            String root = "/api/admin/console/capability-gaps";
            for (String path : new String[] {root, root + "/summary"}) {
                client.get().uri(path).exchange().expectStatus().isUnauthorized();
                client.get()
                        .uri(path)
                        .header("Authorization", x.token("alice"))
                        .exchange()
                        .expectStatus()
                        .isUnauthorized();
            }
            var session =
                    security.login(
                            AdminConsoleSecurityTest.login(AdminConsoleSecurityTest.BASE),
                            AdminConsoleSecurityTest.KEY);
            var admin =
                    client.mutate()
                            .defaultCookie(AdminSecurity.COOKIE, session.cookie().getValue())
                            .build();
            admin.get()
                    .uri(root)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectHeader()
                    .valueEquals("Cache-Control", "no-store")
                    .expectHeader()
                    .valueEquals("X-Content-Type-Options", "nosniff")
                    .expectBody()
                    .jsonPath("$.items[0].requirementText")
                    .isEqualTo("private requirement");
            admin.get()
                    .uri(root + "/summary")
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.pendingCount")
                    .isEqualTo(1);
            admin.get().uri(root + "?limit=101").exchange().expectStatus().isBadRequest();
            admin.get().uri(root + "?cursor=bad").exchange().expectStatus().isBadRequest();
            admin.post().uri(root).exchange().expectStatus().isEqualTo(405);
            var disabled =
                    WebTestClient.bindToController(
                                    new CapabilityGapsController(
                                            security, x.service(false, 604800000, 50), tasks))
                            .build()
                            .mutate()
                            .defaultCookie(AdminSecurity.COOKIE, session.cookie().getValue())
                            .build();
            disabled.get().uri(root).exchange().expectStatus().isNotFound();
            disabled.get().uri(root + "/summary").exchange().expectStatus().isNotFound();
            security.logout(
                    AdminConsoleSecurityTest.request(
                            session.cookie().getValue(),
                            session.session().csrfToken(),
                            AdminConsoleSecurityTest.BASE));
            admin.get().uri(root).exchange().expectStatus().isUnauthorized();
        } finally {
            tasks.close();
        }
    }
}
