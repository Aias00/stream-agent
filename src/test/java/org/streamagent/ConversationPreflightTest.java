package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.routing.*;
import org.streamagent.domain.security.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class ConversationPreflightTest {
    static class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f = new DurableStoreTest.Fixture("h2");
        final AgentConfiguration agents = mock(AgentConfiguration.class);
        final SessionSecurity security = mock(SessionSecurity.class);
        final AgentAcl acl = mock(AgentAcl.class);
        final AgentToolManagement tools = mock(AgentToolManagement.class);
        final ObjectMapper json = new ObjectMapper();
        final ConversationPreflight service;

        Fixture() {
            var factory = new StaticListableBeanFactory();
            factory.addBean("tools", tools);
            when(agents.get(anyString())).thenAnswer(a -> config(a.getArgument(0)));
            when(security.allowsAgent(any(), anyString())).thenReturn(true);
            when(security.identity(anyString()))
                    .thenReturn(
                            new SessionSecurity.Identity(
                                    "tenant", "user", Set.of(), Map.of(), Long.MAX_VALUE));
            when(tools.catalog()).thenReturn(List.of());
            service =
                    new ConversationPreflight(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            json,
                            agents,
                            security,
                            acl,
                            factory.getBeanProvider(AgentToolManagement.class),
                            mock(AdminAudit.class));
            factory.addBean("preflight", service);
            ReflectionTestUtils.setField(
                    f.store, "chatPreflight", factory.getBeanProvider(ConversationPreflight.class));
        }

        AgentConfiguration.Configuration config(String id) {
            return new AgentConfiguration.Configuration(
                    id, 1, id, "", true, 16000, 10, 4, 64000, 24000, 88000, List.of(), 10, 1, 0);
        }

        RuleRouter.Rule rule(String id, String target) {
            return new RuleRouter.Rule(
                    id,
                    10,
                    List.of(
                            new RuleRouter.Condition(
                                    "/text",
                                    RuleRouter.Operator.COMMAND,
                                    json.getNodeFactory().textNode("/review"))),
                    new RuleRouter.Target(target, "current"));
        }

        void policy(
                List<RuleRouter.Rule> rules,
                RuleRouter.Target fallback,
                Map<String, ConversationPreflight.Requirements> requirements) {
            var old = service.settings();
            service.save(
                    new ConversationPreflight.Settings(
                            old.revision(),
                            new RuleRouter.Policy("chat", "1", rules, fallback),
                            requirements),
                    "test");
        }

        DurableStore.Binding bind(boolean auto) {
            var credentials =
                    f.store.create(UUID.randomUUID().toString(), null, auto ? null : "default");
            return f.store.attach(
                    credentials.session_id(),
                    credentials.resume_token(),
                    credentials.client_stream_id(),
                    0);
        }

        public void close() {
            f.close();
        }
    }

    @Test
    void firstTurnUsesRulesAndRetriesDoNotRerouteAnAcceptedCommand() {
        try (var x = new Fixture()) {
            x.policy(
                    List.of(x.rule("review", "reviewer")),
                    new RuleRouter.Target("default", "current"),
                    Map.of());
            var b = x.bind(true);
            var c = DurableStoreTest.command(1, "/review change");
            var accepted = x.f.store.accept(b, c);
            assertEquals(
                    "reviewer",
                    x.f.db.queryForObject(
                            "SELECT agent_id FROM agent_session WHERE session_id=?",
                            String.class,
                            b.sessionId()));
            assertEquals("CREATED", x.f.store.run(accepted.runId()).status());
            assertTrue(x.f.store.accept(b, c).duplicate());
            assertEquals(
                    1,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_chat_preflight", Integer.class));
        }
    }

    @Test
    void missingToolsFailBeforeWorkerAdmissionAndDoNotPoisonCommandSequence() {
        try (var x = new Fixture()) {
            x.policy(
                    List.of(),
                    new RuleRouter.Target("default", "current"),
                    Map.of(
                            "default",
                            new ConversationPreflight.Requirements(
                                    List.of("missing_tool@1"), List.of())));
            var b = x.bind(true);
            var denied = x.f.store.accept(b, DurableStoreTest.command(1, "request"));
            assertEquals("FAILED", x.f.store.run(denied.runId()).status());
            assertNull(x.f.store.claim(denied.runId(), "worker", 60000));
            assertTrue(x.service.read(b.sessionId(), denied.runId()).get("recorded").equals(true));
            assertEquals(
                    0,
                    x.f.db.queryForObject("SELECT COUNT(*) FROM agent_model_usage", Integer.class));
            x.policy(List.of(), new RuleRouter.Target("default", "current"), Map.of());
            var next = x.f.store.accept(b, DurableStoreTest.command(2, "next request"));
            assertEquals("CREATED", x.f.store.run(next.runId()).status());
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> x.service.read("other", denied.runId()));
        }
    }

    @Test
    void ambiguityAndRevocationNeverDowngradeAndExistingConversationNeverSwitches() {
        try (var x = new Fixture()) {
            x.policy(
                    List.of(x.rule("one", "one"), x.rule("two", "two")),
                    new RuleRouter.Target("default", "current"),
                    Map.of());
            var b = x.bind(true);
            var denied = x.f.store.accept(b, DurableStoreTest.command(1, "/review x"));
            assertEquals("FAILED", x.f.store.run(denied.runId()).status());
            x.policy(
                    List.of(x.rule("one", "one")),
                    new RuleRouter.Target("default", "current"),
                    Map.of());
            when(x.security.allowsAgent(any(), eq("one"))).thenReturn(false);
            var revoked = x.f.store.accept(b, DurableStoreTest.command(2, "/review x"));
            assertEquals("FAILED", x.f.store.run(revoked.runId()).status());
            when(x.security.allowsAgent(any(), eq("one"))).thenReturn(true);
            var explicit = x.bind(true);
            var first = x.f.store.accept(explicit, DurableStoreTest.command(1, "ordinary request"));
            var refused = x.f.store.accept(explicit, DurableStoreTest.command(2, "/review x"));
            assertEquals("FAILED", x.f.store.run(refused.runId()).status());
            assertEquals("CREATED", x.f.store.run(first.runId()).status());
            assertEquals(
                    "default",
                    x.f.db.queryForObject(
                            "SELECT agent_id FROM agent_session WHERE session_id=?",
                            String.class,
                            explicit.sessionId()));
        }
    }

    @Test
    void pausedBoundAgentRejectsNewCommandsWithoutConsumingTheirIdentity() {
        try (var x = new Fixture()) {
            var b = x.bind(false);
            var first = DurableStoreTest.command(1, "before pause");
            x.f.store.accept(b, first);
            doThrow(new DurableStore.ProtocolException("agent_disabled", 0))
                    .when(x.agents)
                    .requireEnabled("default");
            assertTrue(x.f.store.accept(b, first).duplicate());
            var next = DurableStoreTest.command(2, "retry after pause");
            assertEquals(
                    "agent_disabled",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () -> x.f.store.accept(b, next))
                            .code);
            assertEquals(2, x.f.store.unacceptedSequence(b, next));
            assertEquals(1, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            doNothing().when(x.agents).requireEnabled("default");
            assertFalse(x.f.store.accept(b, next).duplicate());
            assertEquals(2, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }

    @Test
    void policyUsesOptimisticRevisionAndRejectsUnknownFields() {
        try (var x = new Fixture()) {
            var old = x.service.settings();
            x.service.save(old, "test");
            assertThrows(AgentConfiguration.Conflict.class, () -> x.service.save(old, "test"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> x.service.request("{\"revision\":0,\"unknown\":true}"));
        }
    }

    @Test
    void schemaAndResourcePermissionsAreCheckedWithoutGrantingAccess() throws Exception {
        try (var x = new Fixture()) {
            var schema =
                    x.json.readTree(
                            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"minLength\":20}},\"required\":[\"text\"]}");
            x.policy(
                    List.of(),
                    new RuleRouter.Target("default", "current"),
                    Map.of(
                            "default",
                            new ConversationPreflight.Requirements(List.of(), List.of(), schema)));
            var b = x.bind(true);
            var rejected = x.f.store.accept(b, DurableStoreTest.command(1, "short"));
            assertEquals("FAILED", x.f.store.run(rejected.runId()).status());
            x.policy(
                    List.of(),
                    new RuleRouter.Target("default", "current"),
                    Map.of(
                            "default",
                            new ConversationPreflight.Requirements(
                                    List.of(),
                                    List.of(
                                            new AgentAcl.Permission(
                                                    "repository:one", Set.of("read"))))));
            when(x.acl.get(eq("default"), eq(""), anyString()))
                    .thenReturn(new AgentAcl.Policy("default", "", "", 0, List.of()));
            var denied = x.f.store.accept(b, DurableStoreTest.command(2, "request"));
            assertEquals("FAILED", x.f.store.run(denied.runId()).status());
            when(x.acl.get(eq("default"), eq(""), anyString()))
                    .thenReturn(
                            new AgentAcl.Policy(
                                    "default",
                                    "",
                                    "",
                                    1,
                                    List.of(
                                            new AgentAcl.Permission(
                                                    "repository:one", Set.of("read")))));
            var allowed = x.f.store.accept(b, DurableStoreTest.command(3, "request"));
            assertEquals("CREATED", x.f.store.run(allowed.runId()).status());
            verify(x.acl, never()).save(anyString(), any(), anyString());
        }
    }
}
