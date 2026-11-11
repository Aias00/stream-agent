package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.conversation.*;
import org.streamagent.domain.model.*;
import org.streamagent.domain.security.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;

class ApplicationConversationsTest {
    static class Fixture extends ApiPlatformTest.Fixture {
        final Conversations conversations;
        final SessionSecurity security;
        final TenantGovernance governance;
        final ApiAccess.Principal caller;
        final ApiAccess.Issued credential;

        Fixture() throws Exception {
            super("h2");
            security = (SessionSecurity) ReflectionTestUtils.getField(base.store, "security");
            governance = (TenantGovernance) ReflectionTestUtils.getField(base.store, "governance");
            var audit = new AdminAudit(base.db, ApiPlatformTest.JSON);
            var tenants = new ApplicationTenants(base.db, governance, audit);
            var beans = new StaticListableBeanFactory();
            beans.addBean("tenants", tenants);
            ReflectionTestUtils.setField(
                    access, "applicationTenants", beans.getBeanProvider(ApplicationTenants.class));
            ReflectionTestUtils.setField(
                    governance,
                    "applicationTenants",
                    beans.getBeanProvider(ApplicationTenants.class));
            agents.create(
                    new AgentConfiguration.Configuration(
                            "conversation",
                            0,
                            "Conversation",
                            "Talk naturally.",
                            true,
                            16000,
                            8,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of(),
                            4,
                            0,
                            0),
                    "admin");
            conversations =
                    new Conversations(
                            base.db,
                            base.store,
                            access,
                            agents,
                            catalog,
                            governance,
                            new ModelSettings(),
                            ApiPlatformTest.JSON,
                            audit);
            beans.addBean("conversations", conversations);
            ReflectionTestUtils.setField(
                    access, "conversations", beans.getBeanProvider(Conversations.class));
            ReflectionTestUtils.setField(
                    agents, "conversations", beans.getBeanProvider(Conversations.class));
            ReflectionTestUtils.setField(
                    base.store, "conversations", beans.getBeanProvider(Conversations.class));
            conversations.publish(
                    new Conversations.Publication(
                            "chat", "1", "conversation", null, null, null, null, 3600),
                    agents.get("conversation").revision(),
                    "admin");
            client("alpha");
            var defaults = ApplicationTenants.defaults("alpha");
            tenants.save(
                    new ApplicationTenants.Policy(
                            "alpha",
                            true,
                            true,
                            0,
                            defaults.tenant(),
                            defaults.subject(),
                            100,
                            100),
                    "admin");
            credential = key("alpha");
            caller =
                    access.authenticate(
                            credential.apiKey(), "conversations:create", "household", "user-1");
            conversations.grant("alpha", "chat", "1", true, "admin");
        }

        String create() {
            return (String) conversations.create(caller, "create", "chat", "1").get("id");
        }

        String session(String id) {
            return base.db.queryForObject(
                    "SELECT session_id FROM agent_conversation WHERE conversation_id=?",
                    String.class,
                    id);
        }

        Conversations.Turn turn(String id, String key, String text) {
            return conversations.turn(caller, id, key, text, null, "", null);
        }
    }

    @Test
    void workerUsesFrozenConversationPromptAndPreviousTurns() throws Exception {
        try (var f = new Fixture()) {
            var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
            var telemetry =
                    new org.streamagent.infrastructure.observability.ExecutionTelemetry(
                            io.micrometer.tracing.Tracer.NOOP, meters);
            var seen =
                    new java.util.concurrent.CopyOnWriteArrayList<java.util.List<Models.Message>>();
            Models models =
                    new Models() {
                        public reactor.core.publisher.Flux<String> chat(
                                java.util.List<Message> messages) {
                            seen.add(java.util.List.copyOf(messages));
                            return reactor.core.publisher.Flux.just("Remembered tea.");
                        }

                        public reactor.core.publisher.Mono<String> transcribe(byte[] pcm) {
                            return reactor.core.publisher.Mono.just("voice input");
                        }

                        public reactor.core.publisher.Flux<byte[]> synthesize(String text) {
                            return reactor.core.publisher.Flux.empty();
                        }

                        public String mode() {
                            return "fake";
                        }
                    };
            var context =
                    new org.streamagent.domain.context.ContextService(
                            null,
                            null,
                            f.base.store,
                            f.base.db,
                            telemetry,
                            false,
                            false,
                            16000,
                            ApiPlatformTest.JSON);
            var budget =
                    new org.streamagent.worker.model.ModelBudget(
                            f.base.db, f.base.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "configuration", f.agents);
            ReflectionTestUtils.setField(budget, "security", f.security);
            var audio =
                    new org.streamagent.infrastructure.output.AudioStorage() {
                        public org.streamagent.proto.ServerEvent externalize(
                                org.streamagent.proto.ServerEvent e) {
                            return e;
                        }

                        public org.streamagent.proto.ServerEvent hydrate(
                                org.streamagent.proto.ServerEvent e) {
                            return e;
                        }
                    };
            org.streamagent.domain.execution.AgentRuntime runtime =
                    new org.streamagent.domain.execution.AgentRuntime() {
                        public Descriptor descriptor() {
                            return NATIVE_DESCRIPTOR;
                        }

                        public Conversation open(
                                org.streamagent.domain.execution.ExecutionContext execution,
                                java.util.List<Models.Message> messages) {
                            return new Conversation() {
                                public reactor.core.publisher.Flux<Models.ChatChunk> next() {
                                    return models.chat(messages)
                                            .map(
                                                    text ->
                                                            new Models.ChatChunk(
                                                                    text, java.util.List.of()));
                                }

                                public boolean continueWith(
                                        String text, java.util.List<Models.ToolCall> calls) {
                                    return false;
                                }

                                public FinalTextMode finalTextMode() {
                                    return FinalTextMode.LAST_TURN;
                                }
                            };
                        }
                    };
            var worker =
                    new org.streamagent.worker.execution.RunWorker(
                            f.base.store,
                            models,
                            audio,
                            10000,
                            telemetry,
                            "conversation-worker",
                            0,
                            1,
                            context,
                            runtime,
                            budget);
            try {
                String id = f.create();
                var first = f.turn(id, "first", "Remember tea");
                worker.start();
                worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(java.time.Duration.ofSeconds(5))
                        .until(() -> "COMPLETED".equals(f.base.store.run(first.runId()).status()));
                var second = f.turn(id, "second", "What drink?");
                worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(java.time.Duration.ofSeconds(5))
                        .until(() -> "COMPLETED".equals(f.base.store.run(second.runId()).status()));
                assertEquals(2, seen.size());
                assertTrue(
                        seen.get(1).stream()
                                .anyMatch(
                                        m ->
                                                m.role().equals("user")
                                                        && m.content().equals("Remember tea")));
                assertTrue(
                        seen.get(1).stream()
                                .anyMatch(
                                        m ->
                                                m.role().equals("assistant")
                                                        && m.content().equals("Remembered tea.")));
                assertTrue(
                        seen.get(1).stream()
                                .anyMatch(
                                        m ->
                                                m.role().equals("system")
                                                        && m.content()
                                                                .contains("Talk naturally.")));
            } finally {
                worker.close();
                meters.close();
            }
        }
    }

    @Test
    void expiredTurnIsCancelledAndDoesNotPoisonTheNextTurn() throws Exception {
        try (var f = new Fixture()) {
            String id = f.create();
            var first = f.turn(id, "first", "hello");
            f.base.db.update(
                    "UPDATE agent_conversation_turn SET deadline=? WHERE turn_id=?",
                    f.base.store.now() - 1,
                    first.id());
            f.conversations.expire();
            assertEquals("CANCELLED", f.base.store.run(first.runId()).status());
            assertNotNull(f.turn(id, "second", "continue"));
        }
    }

    @Test
    void memoryAccessStaysSessionScopedAndRespectsDeploymentWriteSwitch() throws Exception {
        try (var f = new Fixture()) {
            var tools =
                    new org.streamagent.domain.tools.ToolSettings(
                            true,
                            true,
                            java.util.List.of("memory_search", "memory_put"),
                            4,
                            3,
                            20000,
                            8000,
                            24000,
                            "");
            ReflectionTestUtils.setField(f.agents, "tools", tools);
            ReflectionTestUtils.setField(f.conversations, "toolSettings", tools);
            var memory =
                    new org.streamagent.domain.context.MemoryService(
                            f.base.db,
                            f.base.store,
                            new org.streamagent.bootstrap.deployment.DeploymentSettings("all"));
            ReflectionTestUtils.setField(f.conversations, "memory", memory);
            f.agents.create(
                    new AgentConfiguration.Configuration(
                            "memory-agent",
                            0,
                            "Memory",
                            "Remember facts.",
                            true,
                            16000,
                            8,
                            1,
                            16000,
                            2048,
                            64000,
                            java.util.List.of("memory_search", "memory_put"),
                            4,
                            0,
                            0),
                    "admin");
            f.conversations.publish(
                    new Conversations.Publication(
                            "memory", "1", "memory-agent", null, null, null, null, 3600),
                    f.agents.get("memory-agent").revision(),
                    "admin");
            f.conversations.grant("alpha", "memory", "1", true, "admin");
            String id =
                    (String)
                            f.conversations
                                    .create(f.caller, "memory-create", "memory", "1")
                                    .get("id");
            f.conversations.putMemory(f.caller, id, "drink", "tea", 3600L);
            assertEquals("tea", f.conversations.memories(f.caller, id).getFirst().text());
            String other =
                    (String)
                            f.conversations
                                    .create(f.caller, "memory-other", "memory", "1")
                                    .get("id");
            assertTrue(f.conversations.memories(f.caller, other).isEmpty());
            ReflectionTestUtils.setField(
                    f.conversations,
                    "toolSettings",
                    new org.streamagent.domain.tools.ToolSettings(
                            true, false, tools.allowed(), 4, 3, 20000, 8000, 24000, ""));
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.conversations.putMemory(
                                                    f.caller, id, "drink", "coffee", 3600L))
                            .status);
        }
    }

    @Test
    void saturatedSubjectCannotHideAnotherConversationInTheSameApplication() throws Exception {
        try (var f = new Fixture()) {
            String a = f.create();
            var active = f.turn(a, "active", "hello");
            assertNotNull(f.base.store.claim(active.runId(), "worker", 60000));
            String queued =
                    (String)
                            f.conversations
                                    .create(f.caller, "queued-conversation", "chat", "1")
                                    .get("id");
            var waiting = f.turn(queued, "waiting", "wait");
            var other =
                    f.access.authenticate(
                            f.credential.apiKey(), "conversations:create", "household", "user-2");
            String b =
                    (String)
                            f.conversations
                                    .create(other, "other-conversation", "chat", "1")
                                    .get("id");
            var eligible = f.conversations.turn(other, b, "other-turn", "hello", null, "", null);
            var candidates = f.base.store.candidates();
            assertFalse(candidates.contains(waiting.runId()));
            assertTrue(candidates.contains(eligible.runId()));
        }
    }

    @Test
    void speechPublicationFreezesCatalogBindingsAndRevocationFencesActiveTurn() throws Exception {
        try (var f = new Fixture()) {
            var settings = (ModelSettings) ReflectionTestUtils.getField(f.conversations, "models");
            var route = new ModelSettings.Route();
            route.setBaseUrl("http://127.0.0.1:1/v1");
            route.setApiKey("private-speech-key");
            settings.getRoutes().put("media", route);
            ((ModelSettings) ReflectionTestUtils.getField(f.catalog, "models"))
                    .getRoutes()
                    .put("media", route);
            var asr =
                    f.catalog.save(
                            new ExecutionSelection.ModelBinding(
                                    "asr", 0, "ASR", true, "media", "asr-model"),
                            "admin");
            var tts =
                    f.catalog.save(
                            new ExecutionSelection.ModelBinding(
                                    "tts", 0, "TTS", true, "media", "tts-model"),
                            "admin");
            var speech =
                    new SpeechPolicy(
                            "voice",
                            "1",
                            SpeechPolicy.Output.TEXT_AND_AUDIO,
                            asr,
                            tts,
                            "alloy",
                            1,
                            16000,
                            24000,
                            30,
                            120,
                            5,
                            5,
                            20);
            assertEquals(
                    422,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.conversations.publishSpeech(speech, "admin"))
                            .status);
            settings.setTtsEnabled(true);
            f.conversations.publishSpeech(speech, "admin");
            assertFalse(
                    f.base.db
                            .queryForObject(
                                    "SELECT definition_json FROM agent_conversation_speech WHERE"
                                            + " policy_id='voice'",
                                    String.class)
                            .contains("private-speech-key"));
            f.conversations.publish(
                    new Conversations.Publication(
                            "voice-chat", "1", "conversation", null, null, "voice", "1", 3600),
                    f.agents.get("conversation").revision(),
                    "admin");
            f.conversations.grant("alpha", "voice-chat", "1", true, "admin");
            String id =
                    (String)
                            f.conversations
                                    .create(f.caller, "voice-create", "voice-chat", "1")
                                    .get("id");
            var turn = f.turn(id, "voice-turn", "hello");
            var run = f.base.store.claim(turn.runId(), "worker", 60000);
            assertNotNull(run);
            f.conversations.enableSpeech("voice", "1", false, "admin");
            assertEquals("CANCELLED", f.base.store.run(run.id()).status());
            assertFalse(
                    f.base.store.output(
                            run,
                            org.streamagent.proto.ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late")
                                    .build()));
        }
    }

    @Test
    void scopedConversationReusesNativeSessionHistoryAndRejectsCrossUser() throws Exception {
        try (var f = new Fixture()) {
            String id = f.create();
            assertEquals(id, f.create());
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
            assertFalse(f.conversations.view(f.caller, id).toString().contains("resume_token"));
            var other =
                    f.access.authenticate(
                            f.credential.apiKey(), "conversations:read", "household", "other");
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.conversations.view(other, id)).status);
            var first = f.turn(id, "turn-one", "Remember tea");
            var run = f.base.store.claim(first.runId(), "worker", 60000);
            assertNotNull(run);
            f.base.store.complete(run, "I remember tea");
            var second = f.turn(id, "turn-two", "What drink?");
            assertEquals(f.session(id), f.base.store.run(second.runId()).sessionId());
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE session_id=?",
                            Integer.class,
                            f.session(id)));
            assertEquals(first.runId(), f.turn(id, "turn-one", "Remember tea").runId());
            assertEquals(
                    409,
                    assertThrows(ApiProblem.class, () -> f.turn(id, "turn-one", "different"))
                            .status);
            try (var scope = f.agents.openForSession(f.session(id))) {
                assertEquals(8, AgentConfiguration.current().historyTurns());
                assertEquals("Talk naturally.", AgentConfiguration.current().systemPrompt());
            }
            assertEquals("OPEN", f.conversations.view(f.caller, id).get("status"));
        }
    }

    @Test
    void rotatedKeyCanContinueButRevocationFencesOldWorkerAndCloseIsIdempotent() throws Exception {
        try (var f = new Fixture()) {
            String id = f.create();
            var first = f.turn(id, "first", "hello");
            var run = f.base.store.claim(first.runId(), "worker", 60000);
            assertNotNull(run);
            var next =
                    f.access.authenticate(
                            f.key("alpha").apiKey(), "conversations:write", "household", "user-1");
            f.access.revoke("alpha", f.caller.keyId(), "admin");
            assertEquals("OPEN", f.conversations.view(next, id).get("status"));
            assertEquals(
                    401,
                    assertThrows(ApiProblem.class, () -> f.conversations.view(f.caller, id))
                            .status);
            f.conversations.grant("alpha", "chat", "1", false, "admin");
            assertFalse(
                    f.base.store.output(
                            run,
                            org.streamagent.proto.ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late")
                                    .build()));
            assertEquals("CANCELLED", f.base.store.run(run.id()).status());
            f.conversations.grant("alpha", "chat", "1", true, "admin");
            assertEquals("CLOSED", f.conversations.close(next, id).get("status"));
            assertEquals("CLOSED", f.conversations.close(next, id).get("status"));
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.conversations.turn(
                                                    next, id, "late", "no", null, "", null))
                            .status);
        }
    }

    @Test
    void takeoverFencesPreviousConnectionAndConcurrentRetryCreatesOneRun() throws Exception {
        try (var f = new Fixture();
                var executor = Executors.newFixedThreadPool(4)) {
            String id = f.create();
            var a = f.conversations.connect(f.caller, id);
            var b = f.conversations.connect(f.caller, id);
            assertFalse(f.base.store.owns(a.binding()));
            assertTrue(f.base.store.owns(b.binding()));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.conversations.turn(f.caller, id, "stale", "hello", null, "", a));
            var results = new ArrayList<Future<Conversations.Turn>>();
            for (int i = 0; i < 4; i++)
                results.add(executor.submit(() -> f.turn(id, "same", "hello")));
            var ids = new HashSet<String>();
            for (var result : results) ids.add(result.get(10, TimeUnit.SECONDS).runId());
            assertEquals(1, ids.size());
            assertEquals(
                    1, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            f.conversations.disconnect(a);
            f.conversations.disconnect(b);
        }
    }

    @Test
    void taskPublicationStillRejectsHistoryAndConversationSnapshotIsFrozen() throws Exception {
        try (var f = new Fixture()) {
            var schema = ApiPlatformTest.JSON.readTree("{\"type\":\"object\"}");
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.access.register(
                                    new ApiAccess.Capability(
                                            "bad", "1", "conversation", schema, schema, 120),
                                    "admin"));
            String id = f.create();
            var old = f.agents.get("conversation");
            f.agents.update(
                    new AgentConfiguration.Configuration(
                            old.id(),
                            old.revision(),
                            old.name(),
                            "New prompt",
                            true,
                            16000,
                            2,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of(),
                            4,
                            0,
                            0),
                    "admin");
            try (var scope = f.agents.openForSession(f.session(id))) {
                assertEquals("Talk naturally.", AgentConfiguration.current().systemPrompt());
                assertEquals(8, AgentConfiguration.current().historyTurns());
            }
            // Client edits must not classify the application conversation as a native-user
            // namespace collision.
            var client = f.access.client("alpha");
            assertDoesNotThrow(() -> f.access.save(client, "admin"));
        }
    }
}
