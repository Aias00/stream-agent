package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.routing.*;
import org.streamagent.domain.security.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.gateway.admin.CapabilityGapsController;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.security.AccountTasksController;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class RouterAgentRecoveryTest {
    private record TestTool(
            String name,
            String description,
            com.fasterxml.jackson.databind.JsonNode parameters,
            boolean writes,
            String version,
            List<org.streamagent.domain.tools.ToolCatalog.ResourceAccess> access)
            implements org.streamagent.domain.tools.ToolCatalog.Definition {}

    static AgentConfiguration agents(CapabilityGapsTest.Fixture x) {
        return new AgentConfiguration(
                x.f.db,
                x.tx,
                new ObjectMapper(),
                new ModelSettings(),
                new ToolSettings(true, false, List.of("clock_now"), 8, 3, 20000, 8000, 24000, ""),
                16000,
                4,
                2);
    }

    static CapabilityGapResolution resolution(
            CapabilityGapsTest.Fixture x, CapabilityGaps gaps, AgentConfiguration agents) {
        var service =
                new CapabilityGapResolution(
                        x.f.db,
                        x.tx,
                        gaps,
                        x.security,
                        agents,
                        new AdminAudit(x.f.db, new ObjectMapper()),
                        new ObjectMapper());
        var beans = new StaticListableBeanFactory();
        org.streamagent.domain.tools.ToolCatalog catalog =
                () ->
                        List.of(
                                new TestTool(
                                        "clock_now",
                                        "clock",
                                        new ObjectMapper().createObjectNode(),
                                        false,
                                        "1",
                                        List.of()));
        beans.addBean("tools", catalog);
        var settings =
                new ToolSettings(true, false, List.of("clock_now"), 8, 3, 20000, 8000, 24000, "");
        ReflectionTestUtils.setField(
                service,
                "toolManagement",
                new AgentToolManagement(
                        new ObjectMapper(),
                        agents,
                        settings,
                        new org.streamagent.domain.access.DeliveryToolCatalog(
                                new ObjectMapper(), List.of()),
                        beans.getBeanProvider(org.streamagent.domain.tools.ToolCatalog.class)));
        return service;
    }

    static void policies(CapabilityGapsTest.Fixture x) {
        var beans = new StaticListableBeanFactory();
        beans.addBean(
                "policy",
                new UserAccessPolicy(
                        x.f.db,
                        x.tx,
                        new ObjectMapper(),
                        null,
                        x.f.store,
                        new AdminAudit(x.f.db, new ObjectMapper())));
        ReflectionTestUtils.setField(
                x.security, "userPolicies", beans.getBeanProvider(UserAccessPolicy.class));
    }

    @Test
    void realConfigurationMustBeLinkedVerifiedOwnedAndRevisionCheckedBeforeResolution()
            throws Exception {
        try (var x = new CapabilityGapsTest.Fixture("h2")) {
            policies(x);
            var gaps = x.service(true, 604800000, 50);
            var agents = agents(x);
            var service = resolution(x, gaps, agents);
            String
                    alice =
                            SessionSecurityTest.token(
                                    "tenant",
                                    "alice",
                                    "runs:read runs:execute runs:cancel tool:clock_now",
                                    "test-issuer",
                                    "test-app",
                                    System.currentTimeMillis() + 3600000),
                    bob = x.token("bob"),
                    other =
                            SessionSecurityTest.token(
                                    "other",
                                    "alice",
                                    "runs:read runs:execute",
                                    "test-issuer",
                                    "test-app",
                                    System.currentTimeMillis() + 3600000);
            var created = gaps.create(alice, "Analyze time", null, "NONE");
            String id = created.gapId();
            assertThrows(DurableStore.ProtocolException.class, () -> service.accountView(bob, id));
            assertThrows(
                    DurableStore.ProtocolException.class, () -> service.accountView(other, id));
            var req =
                    new CapabilityGapResolution.Requirements(
                            "Analyze time", "@deployment", List.of("clock_now"));
            var initial = service.adminView(id);
            var a =
                    agents.create(
                            new AgentConfiguration.Configuration(
                                    "time-agent",
                                    0,
                                    "Time assistant",
                                    "Analyze time",
                                    true,
                                    16000,
                                    10,
                                    4,
                                    16000,
                                    2048,
                                    64000,
                                    List.of("clock_now"),
                                    8,
                                    2,
                                    0),
                            "admin:test");
            assertEquals("OPEN", initial.status());
            assertFalse(initial.usable());
            assertThrows(
                    CapabilityGapResolution.Conflict.class,
                    () ->
                            service.resolve(
                                    id,
                                    new CapabilityGapResolution.Resolve(0, a.revision()),
                                    "admin:test"));
            var linked =
                    service.link(
                            id,
                            new CapabilityGapResolution.Link(0, a.id(), a.revision(), req),
                            "admin:test");
            assertEquals("CONFIGURING", linked.status());
            assertEquals(1, linked.revision());
            assertEquals(1, gaps.pendingCount());
            assertThrows(
                    CapabilityGapResolution.Conflict.class,
                    () ->
                            service.link(
                                    id,
                                    new CapabilityGapResolution.Link(0, a.id(), a.revision(), req),
                                    "admin:stale"));
            var badReq =
                    new CapabilityGapResolution.Requirements(
                            "Analyze time", "missing-model", List.of("clock_now"));
            service.link(
                    id,
                    new CapabilityGapResolution.Link(1, a.id(), a.revision(), badReq),
                    "admin:test");
            assertThrows(
                    CapabilityGapResolution.Unusable.class,
                    () ->
                            service.resolve(
                                    id,
                                    new CapabilityGapResolution.Resolve(2, a.revision()),
                                    "admin:test"));
            service.link(
                    id,
                    new CapabilityGapResolution.Link(2, a.id(), a.revision(), req),
                    "admin:test");
            x.f.db.update(
                    "INSERT INTO"
                        + " agent_user_policy(tenant_id,user_id,revision,permissions_json,allowed_agents_json,updated_at)"
                        + " VALUES('tenant','alice',1,'[\"runs:read\",\"runs:execute\"]','[]',0)");
            assertThrows(
                    CapabilityGapResolution.Unusable.class,
                    () ->
                            service.resolve(
                                    id,
                                    new CapabilityGapResolution.Resolve(3, a.revision()),
                                    "admin:test"));
            assertTrue(service.accountView(alice, id).choices().isEmpty());
            x.f.db.update(
                    "DELETE FROM agent_user_policy WHERE tenant_id='tenant' AND user_id='alice'");
            // Two administrators race on the same revision: exactly one terminal transition and
            // audit.
            var pool = Executors.newFixedThreadPool(2);
            try {
                var start = new CountDownLatch(1);
                var successes = new AtomicInteger();
                var jobs = new ArrayList<Future<?>>();
                for (int i = 0; i < 2; i++)
                    jobs.add(
                            pool.submit(
                                    () -> {
                                        try {
                                            start.await();
                                            service.resolve(
                                                    id,
                                                    new CapabilityGapResolution.Resolve(
                                                            3, a.revision()),
                                                    "admin:test");
                                            successes.incrementAndGet();
                                        } catch (CapabilityGapResolution.Conflict expected) {
                                        } catch (InterruptedException interrupted) {
                                            throw new RuntimeException(interrupted);
                                        }
                                    }));
                start.countDown();
                for (var job : jobs) job.get(5, TimeUnit.SECONDS);
                assertEquals(1, successes.get());
            } finally {
                pool.shutdownNow();
            }
            assertEquals("RESOLVED", service.accountView(alice, id).status());
            assertTrue(service.accountView(alice, id).usable());
            assertEquals(0, gaps.pendingCount());
            assertEquals(
                    1,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE"
                                    + " action_name='capability_gap_resolved'",
                            Integer.class));
            assertEquals(0, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            // Persisted resolution is historical evidence; current use is checked again after
            // edits/revocation.
            var changed =
                    new AgentConfiguration.Configuration(
                            a.id(),
                            a.revision(),
                            a.name(),
                            "changed",
                            true,
                            16000,
                            10,
                            4,
                            16000,
                            2048,
                            64000,
                            a.allowedTools(),
                            8,
                            2,
                            0);
            agents.update(changed, "admin:edit");
            assertFalse(service.accountView(alice, id).usable());
            assertEquals(
                    "CONFIGURATION_OR_AUTHORIZATION_CHANGED",
                    service.accountView(alice, id).reasonCode());
        }
    }

    @Test
    void adminMutationRequiresCookieCsrfOriginAndAnAccountCannotResolve() throws Exception {
        var database = new DatabaseTasks();
        try (var x = new CapabilityGapsTest.Fixture("h2")) {
            var gaps = x.service(true, 604800000, 50);
            var service = resolution(x, gaps, agents(x));
            String alice = x.token("alice"),
                    id = gaps.create(alice, "test request", null, "NONE").gapId();
            var admin =
                    AdminConsoleSecurityTest.security(
                            x.f, true, AdminConsoleSecurityTest.KEY, false, "");
            var controller = new CapabilityGapsController(admin, gaps, database);
            ReflectionTestUtils.setField(controller, "resolution", service);
            var client = WebTestClient.bindToController(controller).build();
            String path =
                    AdminConsoleSecurityTest.BASE + "/api/admin/console/capability-gaps/" + id;
            var body =
                    new CapabilityGapResolution.Link(
                            0,
                            "default",
                            0,
                            new CapabilityGapResolution.Requirements(
                                    "test request", "@deployment", List.of()));
            client.post()
                    .uri(path + "/link")
                    .header("Authorization", alice)
                    .header("Origin", AdminConsoleSecurityTest.BASE)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            var login =
                    admin.login(
                            AdminConsoleSecurityTest.login(AdminConsoleSecurityTest.BASE),
                            AdminConsoleSecurityTest.KEY);
            var session =
                    client.mutate()
                            .defaultCookie(AdminSecurity.COOKIE, login.cookie().getValue())
                            .build();
            session.post()
                    .uri(path + "/link")
                    .header("Origin", AdminConsoleSecurityTest.BASE)
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isForbidden();
            session.post()
                    .uri(path + "/link")
                    .header("Origin", "https://evil.example")
                    .header(AdminSecurity.CSRF_HEADER, login.session().csrfToken())
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isForbidden();
            var authorized =
                    session.mutate()
                            .defaultHeader("Origin", AdminConsoleSecurityTest.BASE)
                            .defaultHeader(AdminSecurity.CSRF_HEADER, login.session().csrfToken())
                            .build();
            authorized
                    .post()
                    .uri(path + "/link")
                    .bodyValue(body)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("CONFIGURING");
            authorized
                    .post()
                    .uri(path + "/resolve")
                    .bodyValue(new CapabilityGapResolution.Resolve(1, 0))
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.status")
                    .isEqualTo("RESOLVED");
            authorized
                    .post()
                    .uri(path + "/resolve")
                    .bodyValue(new CapabilityGapResolution.Resolve(1, 0))
                    .exchange()
                    .expectStatus()
                    .isEqualTo(409);
            var account = new AccountTasksController(null, database, null, gaps);
            ReflectionTestUtils.setField(account, "resolution", service);
            var accounts = WebTestClient.bindToController(account).build();
            accounts.get()
                    .uri("/api/account/tasks/gaps/" + id + "/recovery")
                    .header("Authorization", x.token("bob"))
                    .exchange()
                    .expectStatus()
                    .isUnauthorized();
            accounts.get()
                    .uri("/api/account/tasks/gaps/" + id + "/recovery")
                    .header("Authorization", alice)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody()
                    .jsonPath("$.usable")
                    .isEqualTo(true);
        } finally {
            database.close();
        }
    }

    @Test
    void disabledMissingToolsExpiredAndChangedAgentCannotBeMarkedResolved() throws Exception {
        try (var x = new CapabilityGapsTest.Fixture("h2")) {
            var gaps = x.service(true, 604800000, 50);
            var agents = agents(x);
            var service = resolution(x, gaps, agents);
            String alice = x.token("alice");
            String needsTool = gaps.create(alice, "requires a tool grant", null, "NONE").gapId();
            service.link(
                    needsTool,
                    new CapabilityGapResolution.Link(
                            0,
                            "default",
                            0,
                            new CapabilityGapResolution.Requirements(
                                    "time", "@deployment", List.of("clock_now"))),
                    "admin:test");
            assertThrows(
                    CapabilityGapResolution.Unusable.class,
                    () ->
                            service.resolve(
                                    needsTool,
                                    new CapabilityGapResolution.Resolve(1, 0),
                                    "admin:test"));
            var off =
                    agents.create(
                            new AgentConfiguration.Configuration(
                                    "off",
                                    0,
                                    "Disabled",
                                    "",
                                    false,
                                    16000,
                                    10,
                                    4,
                                    16000,
                                    2048,
                                    64000,
                                    List.of(),
                                    8,
                                    2,
                                    0),
                            "admin:test");
            String disabled = gaps.create(alice, "disabled config", null, "NONE").gapId();
            service.link(
                    disabled,
                    new CapabilityGapResolution.Link(
                            0,
                            "off",
                            off.revision(),
                            new CapabilityGapResolution.Requirements(
                                    "time", "@deployment", List.of())),
                    "admin:test");
            assertThrows(
                    CapabilityGapResolution.Unusable.class,
                    () ->
                            service.resolve(
                                    disabled,
                                    new CapabilityGapResolution.Resolve(1, off.revision()),
                                    "admin:test"));
            for (var tools : List.of(List.of("not_installed"), List.<String>of())) {
                String id = gaps.create(alice, "requirement " + tools, null, "MODEL").gapId();
                service.link(
                        id,
                        new CapabilityGapResolution.Link(
                                0,
                                "default",
                                0,
                                new CapabilityGapResolution.Requirements(
                                        "requirement", "@deployment", tools)),
                        "admin:test");
                if (tools.isEmpty())
                    x.f.db.update(
                            "UPDATE agent_capability_gap SET expires_at=1 WHERE gap_id=?", id);
                Class<? extends RuntimeException> expected =
                        tools.isEmpty()
                                ? CapabilityGapResolution.Conflict.class
                                : CapabilityGapResolution.Unusable.class;
                assertThrows(
                        expected,
                        () ->
                                service.resolve(
                                        id,
                                        new CapabilityGapResolution.Resolve(1, 0),
                                        "admin:test"));
                assertNotEquals(
                        "RESOLVED",
                        gaps.listForAccount(alice, "", 10).items().stream()
                                .filter(g -> g.gapId().equals(id))
                                .findFirst()
                                .orElseThrow()
                                .status());
            }
            String stale = gaps.create(alice, "concurrent Agent edit", null, "NONE").gapId();
            service.link(
                    stale,
                    new CapabilityGapResolution.Link(
                            0,
                            "default",
                            0,
                            new CapabilityGapResolution.Requirements(
                                    "time", "@deployment", List.of())),
                    "admin:test");
            var mapper = new ObjectMapper();
            agents.update(
                    mapper.treeToValue(
                            ((com.fasterxml.jackson.databind.node.ObjectNode)
                                            mapper.valueToTree(agents.get()))
                                    .put("systemPrompt", "concurrently changed"),
                            AgentConfiguration.Configuration.class),
                    "admin:other");
            assertThrows(
                    CapabilityGapResolution.Unusable.class,
                    () ->
                            service.resolve(
                                    stale,
                                    new CapabilityGapResolution.Resolve(1, 0),
                                    "admin:test"));
            x.f.db.update("UPDATE agent_capability_gap SET expires_at=1");
            gaps.cleanup();
            assertEquals(
                    0,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_capability_gap_resolution", Integer.class));
            assertEquals(
                    0,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_capability_gap WHERE owner_identity_json IS"
                                    + " NOT NULL",
                            Integer.class));
        }
    }

    @Test
    void historicalRequestsRequireFreshOwnerVerificationBeforeTheyCanResolve() throws Exception {
        try (var x = new CapabilityGapsTest.Fixture("h2")) {
            var gaps = x.service(true, 604800000, 50);
            var service = resolution(x, gaps, agents(x));
            var token = x.token("alice");
            String id = gaps.create(token, "legacy requirement", null, "MODEL").gapId();
            x.f.db.update(
                    "UPDATE agent_capability_gap SET owner_identity_json=NULL WHERE gap_id=?", id);
            service.link(
                    id,
                    new CapabilityGapResolution.Link(
                            0,
                            "default",
                            0,
                            new CapabilityGapResolution.Requirements(
                                    "legacy requirement", "@deployment", List.of())),
                    "admin:test");
            assertEquals(
                    "REQUESTER_REVALIDATION_REQUIRED", service.accountView(token, id).reasonCode());
            assertThrows(
                    CapabilityGapResolution.Unusable.class,
                    () ->
                            service.resolve(
                                    id, new CapabilityGapResolution.Resolve(1, 0), "admin:test"));
            assertEquals(id, gaps.create(token, "legacy requirement", null, "MODEL").gapId());
            assertEquals(2, service.adminView(id).revision());
            assertEquals(
                    "RESOLVED",
                    service.resolve(id, new CapabilityGapResolution.Resolve(2, 0), "admin:test")
                            .status());
        }
    }

    @Test
    void manualConversationCommandsRemainIdempotentAcrossLostAcknowledgements() throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            var credentials = x.create(x.token("tenant", "alice"));
            var binding =
                    x.f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var command = DurableStoreTest.command(1, "local recovery test data");
            var accepted = x.f.store.accept(binding, command);
            var replay = x.f.store.accept(binding, command);
            assertTrue(replay.duplicate());
            assertEquals(accepted.runId(), replay.runId());
            assertEquals(1, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            x.security.currentCaller(
                                    credentials.session_id(),
                                    x.token("other", "alice"),
                                    "runs:execute",
                                    true));
            assertEquals(1, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }

    @Test
    void advisorSafeCodesDoNotConfuseProviderFailureAmbiguityAndNoTargets() throws Exception {
        var database = new DatabaseTasks();
        try (var x = new AccountConversationsTest.Fixture()) {
            var json = new ObjectMapper();
            var models = new ModelSettings();
            models.setMode("compatible");
            models.setBaseUrl("http://127.0.0.1/v1");
            models.setChatModel("classifier");
            var tx =
                    new org.springframework.transaction.support.TransactionTemplate(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                    x.f.db.getDataSource()));
            var agents =
                    new AgentConfiguration(
                            x.f.db,
                            tx,
                            json,
                            new ModelSettings(),
                            new ToolSettings(true, false, List.of(), 8, 3, 20000, 8000, 24000, ""),
                            16000,
                            4,
                            2);
            var config = agents.get();
            var beans = new StaticListableBeanFactory();
            var policy =
                    new ConversationPreflight(
                            x.f.db,
                            tx,
                            json,
                            agents,
                            x.security,
                            null,
                            beans.getBeanProvider(AgentToolManagement.class),
                            new AdminAudit(x.f.db, json));
            var settings =
                    new ConversationPreflight.Settings(
                            0,
                            new RuleRouter.Policy(
                                    "chat",
                                    "1",
                                    List.of(),
                                    new RuleRouter.Target("default", "current")),
                            Map.of(),
                            new ConversationPreflight.Router(true, null, 0.8, 3));
            x.f.db.update(
                    "INSERT INTO agent_chat_routing_policy(policy_key,revision,definition_json)"
                            + " VALUES(1,0,?)",
                    json.writeValueAsString(settings));
            var advisor =
                    new RouterAdvisor(
                            new AccountTasks(x.f.db, x.security, x.history),
                            x.security,
                            agents,
                            policy,
                            models,
                            beans.getBeanProvider(ExecutionCatalog.class),
                            database,
                            x.f.db,
                            tx,
                            json);
            String alice = x.token("tenant", "alice");
            for (var sample :
                    List.of(
                            Map.entry(503, "MODEL_TRANSIENT"),
                            Map.entry(429, "MODEL_RATE_LIMIT"),
                            Map.entry(401, "MODEL_CONFIG"),
                            Map.entry(200, "MODEL_INVALID_RESPONSE"))) {
                ReflectionTestUtils.setField(
                        advisor,
                        "http",
                        WebClient.builder()
                                .exchangeFunction(
                                        req ->
                                                Mono.just(
                                                        ClientResponse.create(
                                                                        HttpStatusCode.valueOf(
                                                                                sample.getKey()))
                                                                .header(
                                                                        "Content-Type",
                                                                        "application/json")
                                                                .body(
                                                                        "{\"internal\":\"secret"
                                                                                + " diagnostic\"}")
                                                                .build())));
                var advice =
                        advisor.advise(
                                        alice,
                                        new RouterAdvisor.Request("test data, no external action"))
                                .block(Duration.ofSeconds(3));
                assertEquals("CLARIFY", advice.action());
                assertEquals(sample.getValue(), advice.reasonCode());
                assertFalse(advice.question().contains("secret"));
            }
            ReflectionTestUtils.setField(
                    advisor, "http", WebClient.builder().exchangeFunction(req -> Mono.never()));
            assertEquals(
                    "MODEL_TIMEOUT",
                    advisor.advise(alice, new RouterAdvisor.Request("test"))
                            .block(Duration.ofSeconds(5))
                            .reasonCode());
            String ambiguous =
                    json.writeValueAsString(
                            Map.of(
                                    "choices",
                                    List.of(
                                            Map.of(
                                                    "message",
                                                    Map.of(
                                                            "content",
                                                            json.writeValueAsString(
                                                                    Map.of(
                                                                            "action",
                                                                            "CLARIFY",
                                                                            "agentId",
                                                                            "",
                                                                            "runId",
                                                                            "",
                                                                            "confidence",
                                                                            0.3,
                                                                            "question",
                                                                            "Which task?")))))));
            ReflectionTestUtils.setField(
                    advisor,
                    "http",
                    WebClient.builder()
                            .exchangeFunction(
                                    req ->
                                            Mono.just(
                                                    ClientResponse.create(HttpStatus.OK)
                                                            .header(
                                                                    "Content-Type",
                                                                    "application/json")
                                                            .body(ambiguous)
                                                            .build())));
            assertEquals(
                    "AMBIGUOUS",
                    advisor.advise(alice, new RouterAdvisor.Request("test"))
                            .block(Duration.ofSeconds(3))
                            .reasonCode());
            agents.update(
                    json.treeToValue(
                            ((com.fasterxml.jackson.databind.node.ObjectNode)
                                            json.valueToTree(config))
                                    .put("enabled", false),
                            AgentConfiguration.Configuration.class),
                    "admin:test");
            assertEquals(
                    "NO_AUTHORIZED_TARGET",
                    advisor.advise(alice, new RouterAdvisor.Request("test"))
                            .block(Duration.ofSeconds(3))
                            .reasonCode());
            var disabled = agents.get();
            agents.update(
                    json.treeToValue(
                            ((com.fasterxml.jackson.databind.node.ObjectNode)
                                            json.valueToTree(disabled))
                                    .put("enabled", true),
                            AgentConfiguration.Configuration.class),
                    "admin:test");
            models.setProtocol("anthropic");
            assertEquals(
                    "MODEL_CONFIG",
                    advisor.advise(alice, new RouterAdvisor.Request("test"))
                            .block(Duration.ofSeconds(3))
                            .reasonCode());
            models.setProtocol("openai-chat");
            models.setBaseUrl("relative-path");
            var invalidConfig =
                    advisor.advise(alice, new RouterAdvisor.Request("test"))
                            .block(Duration.ofSeconds(3));
            assertEquals("MODEL_CONFIG", invalidConfig.reasonCode());
            assertEquals(
                    "MODEL_CONFIG", json.valueToTree(invalidConfig).path("reasonCode").asText());
            var explicit = x.create(alice);
            assertEquals(
                    "EXPLICIT",
                    advisor.advise(alice, new RouterAdvisor.Request("test", explicit.session_id()))
                            .block(Duration.ofSeconds(3))
                            .source());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            advisor.advise(
                                            x.token("other", "alice"),
                                            new RouterAdvisor.Request(
                                                    "test", explicit.session_id()))
                                    .block());
            assertEquals(0, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        } finally {
            database.close();
        }
    }
}
