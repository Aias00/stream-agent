package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.routing.*;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

class RouterAdvisorTest {
    @Test
    void modelDecisionsAreBoundedToAuthorizedTargetsRevalidatedAndNeverExecuted() throws Exception {
        try (var x = new AccountConversationsTest.Fixture()) {
            String token = x.token("tenant", "alice");
            var credentials = x.create(token);
            var binding =
                    x.f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var run = x.f.store.accept(binding, DurableStoreTest.command(1, "existing task"));
            var answer = new AtomicReference<String>();
            var json = new ObjectMapper();
            var server =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .route(
                                    r ->
                                            r.post(
                                                    "/v1/chat/completions",
                                                    (req, res) ->
                                                            req.receive()
                                                                    .then(
                                                                            res.header(
                                                                                            "Content-Type",
                                                                                            "application/json")
                                                                                    .sendString(
                                                                                            Mono
                                                                                                    .fromSupplier(
                                                                                                            () -> {
                                                                                                                try {
                                                                                                                    return json
                                                                                                                            .writeValueAsString(
                                                                                                                                    Map
                                                                                                                                            .of(
                                                                                                                                                    "choices",
                                                                                                                                                    List
                                                                                                                                                            .of(
                                                                                                                                                                    Map
                                                                                                                                                                            .of(
                                                                                                                                                                                    "message",
                                                                                                                                                                                    Map
                                                                                                                                                                                            .of(
                                                                                                                                                                                                    "content",
                                                                                                                                                                                                    answer
                                                                                                                                                                                                            .get()))),
                                                                                                                                                    "usage",
                                                                                                                                                    Map
                                                                                                                                                            .of(
                                                                                                                                                                    "prompt_tokens",
                                                                                                                                                                    10,
                                                                                                                                                                    "completion_tokens",
                                                                                                                                                                    20)));
                                                                                                                } catch (
                                                                                                                        Exception
                                                                                                                                e) {
                                                                                                                    throw new RuntimeException(
                                                                                                                            e);
                                                                                                                }
                                                                                                            }))
                                                                                    .then())))
                            .bindNow();
            var database = new DatabaseTasks();
            try {
                var models = new ModelSettings();
                models.setMode("compatible");
                models.setChatModel("classifier");
                models.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
                var agents = mock(AgentConfiguration.class);
                when(agents.list())
                        .thenReturn(
                                List.of(
                                        new AgentConfiguration.Configuration(
                                                "default", 1, "Default", "", true, 16000, 10, 4,
                                                16000, 2048, 64000, List.of(), 8, 2, 0)));
                var policy = mock(ConversationPreflight.class);
                when(policy.settings())
                        .thenReturn(
                                new ConversationPreflight.Settings(
                                        0,
                                        new RuleRouter.Policy(
                                                "chat",
                                                "1",
                                                List.of(),
                                                new RuleRouter.Target("default", "current")),
                                        Map.of(),
                                        new ConversationPreflight.Router(true, null, 0.8, 5)));
                var factory = new StaticListableBeanFactory();
                var service =
                        new RouterAdvisor(
                                new AccountTasks(x.f.db, x.security, x.history),
                                x.security,
                                agents,
                                policy,
                                models,
                                factory.getBeanProvider(ExecutionCatalog.class),
                                database,
                                x.f.db,
                                new TransactionTemplate(
                                        new DataSourceTransactionManager(x.f.db.getDataSource())),
                                json);
                var pinned =
                        service.advise(
                                        token,
                                        new RouterAdvisor.Request(
                                                "manually selected conversation",
                                                credentials.session_id()))
                                .block(Duration.ofSeconds(5));
                assertEquals("EXPLICIT", pinned.source());
                assertEquals(credentials.session_id(), pinned.sessionId());
                assertEquals(
                        0,
                        x.f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_router_call", Integer.class));
                answer.set(
                        json.writeValueAsString(
                                Map.of(
                                        "action",
                                        "CONTINUE_TASK",
                                        "agentId",
                                        "default",
                                        "runId",
                                        run.runId(),
                                        "confidence",
                                        0.95,
                                        "question",
                                        "")));
                var advice =
                        service.advise(
                                        token,
                                        new RouterAdvisor.Request("continue the existing task"))
                                .block(Duration.ofSeconds(5));
                assertEquals("CONTINUE_TASK", advice.action());
                assertEquals(credentials.session_id(), advice.sessionId());
                assertEquals(
                        1, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
                assertEquals("CREATED", x.f.store.run(run.runId()).status());
                answer.set(
                        json.writeValueAsString(
                                Map.of(
                                        "action",
                                        "STOP_TASK",
                                        "agentId",
                                        "default",
                                        "runId",
                                        UUID.randomUUID().toString(),
                                        "confidence",
                                        0.95,
                                        "question",
                                        "")));
                assertEquals(
                        "CLARIFY",
                        service.advise(token, new RouterAdvisor.Request("stop another task"))
                                .block(Duration.ofSeconds(5))
                                .action());
                assertEquals(
                        1,
                        x.f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_router_call WHERE state='COMPLETED' AND"
                                        + " input_tokens=10 AND output_tokens=20",
                                Integer.class));
                answer.set(
                        json.writeValueAsString(
                                Map.of(
                                        "action",
                                        "NEW_TASK",
                                        "agentId",
                                        "default",
                                        "runId",
                                        "",
                                        "confidence",
                                        0.2,
                                        "question",
                                        "")));
                assertEquals(
                        "CLARIFY",
                        service.advise(token, new RouterAdvisor.Request("ambiguous"))
                                .block(Duration.ofSeconds(5))
                                .action());
                assertEquals(
                        1, x.f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            } finally {
                database.close();
                server.disposeNow();
            }
        }
    }
}
