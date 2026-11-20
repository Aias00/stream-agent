package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.TokenBudgetPolicy;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.ModelUsageRetries;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.model.*;

import java.net.URI;
import java.util.concurrent.TimeUnit;

class ProxyModelAccountingTest {
    @Test
    void proxyDiagnosticCallIdJoinsTheSameFencedUsageRow() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var meters = new SimpleMeterRegistry();
        var upstream =
                reactor.netty.http.server.HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                "/v1/chat/completions",
                                                (req, res) ->
                                                        res.status(429)
                                                                .sendString(
                                                                        reactor.core.publisher.Mono
                                                                                .just("fixture"))))
                        .bindNow();
        try (var f = new DurableStoreTest.Fixture("h2");
                var retries = new ModelUsageRetries(f.db, meters)) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store.accept(binding, DurableStoreTest.command(1, "proxy")).runId(),
                            "worker",
                            60000);
            var settings = new ModelCapacitySettings();
            settings.setEnabled(false);
            var models = new ModelSettings();
            models.setMode("compatible");
            var capacity =
                    new ModelCapacity(
                            f.db,
                            f.store,
                            settings,
                            models,
                            new ExecutionTelemetry(Tracer.NOOP, meters));
            var accounting =
                    new ProxyModelAccounting(
                            f.db,
                            f.store,
                            capacity,
                            new TokenBudgetPolicy(f.db, "", "", "observe-only"),
                            retries);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                            () -> {});
            try (var proxy = new RunModelProxy(json, accounting);
                    var grant =
                            proxy.grant(
                                    context,
                                    new RunModelProxy.Target(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + upstream.port()
                                                            + "/v1/chat/completions"),
                                            "fixture",
                                            "fixture"));
                    var client = java.net.http.HttpClient.newHttpClient()) {
                var request =
                        java.net.http.HttpRequest.newBuilder(
                                        URI.create(grant.baseUrl() + "/chat/completions"))
                                .header("Authorization", "Bearer " + grant.token())
                                .header("Content-Type", "application/json")
                                .POST(
                                        java.net.http.HttpRequest.BodyPublishers.ofString(
                                                "{\"model\":\"fixture\",\"stream\":true,\"messages\":[]}"))
                                .build();
                assertEquals(
                        429,
                        client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString())
                                .statusCode());
                String id = (String) grant.diagnostics().get("accountingCallId");
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE call_id=? AND"
                                        + " run_id=? AND execution_epoch=?",
                                Integer.class,
                                id,
                                run.id(),
                                run.epoch()));
                assertNull(
                        f.db.queryForObject(
                                "SELECT actual_output_tokens FROM agent_model_usage WHERE"
                                        + " call_id=?",
                                Long.class,
                                id));
                assertEquals("UPSTREAM_HTTP_REJECT", grant.diagnostics().get("terminal"));
            }
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void proxySharesNativeCapacityAndPersistsOneRowPerAttempt() {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture("h2");
                var retries = new ModelUsageRetries(f.db, meters)) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store.accept(binding, DurableStoreTest.command(1, "proxy")).runId(),
                            "worker",
                            60000);
            var settings = new ModelCapacitySettings();
            settings.setEnabled(true);
            settings.getBuckets().get("default").setMaxConcurrent(1);
            var models = new ModelSettings();
            models.setMode("compatible");
            var capacity =
                    new ModelCapacity(
                            f.db,
                            f.store,
                            settings,
                            models,
                            new ExecutionTelemetry(Tracer.NOOP, meters));
            var accounting =
                    new ProxyModelAccounting(
                            f.db,
                            f.store,
                            capacity,
                            new TokenBudgetPolicy(f.db, "", "", "observe-only"),
                            retries);
            var context =
                    new ExecutionContext(
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                            () -> {});
            var target =
                    new RunModelProxy.Target(
                            URI.create("http://127.0.0.1:1/v1/chat/completions"), "key", "model");
            var call = accounting.start(context, target);
            assertThrows(ModelCapacity.Limited.class, () -> accounting.start(context, target));
            assertThrows(
                    ModelCapacity.Limited.class,
                    () ->
                            f.store.fenced(
                                    run,
                                    () ->
                                            capacity.admit(
                                                    run,
                                                    java.util.UUID.randomUUID().toString(),
                                                    "default",
                                                    "default",
                                                    0)));
            call.record(new ProxyUsageParser.Usage(10L, 3L, 2L, true, true));
            call.finish(new ProxyUsageParser.Usage(10L, 3L, 2L, true, true));
            call.finish(new ProxyUsageParser.Usage(99L, 99L, 0L, true, true));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run.id()));
            assertEquals(
                    3L,
                    f.db.queryForObject(
                            "SELECT actual_output_tokens FROM agent_model_usage WHERE run_id=?",
                            Long.class,
                            run.id()));
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_model_permit", Integer.class));
            var missing = accounting.start(context, target);
            missing.finish(new ProxyUsageParser.Usage(null, null, null, true, true));
            missing.record(new ProxyUsageParser.Usage(99L, 99L, 0L, true, true));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=? AND"
                                    + " actual_output_tokens IS NULL",
                            Integer.class,
                            run.id()));
            var invalid = accounting.start(context, target);
            invalid.record(new ProxyUsageParser.Usage(10L, 3L, 2L, false, true));
            invalid.finish(new ProxyUsageParser.Usage(null, null, null, false, false));
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=? AND"
                                    + " actual_output_tokens IS NULL",
                            Integer.class,
                            run.id()));
            var enforced =
                    new ProxyModelAccounting(
                            f.db, f.store, capacity, new TokenBudgetPolicy(f.db, ""), retries);
            assertThrows(IllegalStateException.class, () -> enforced.start(context, target));
            f.store.complete(run, "done");
            assertThrows(
                    java.util.concurrent.CancellationException.class,
                    () -> accounting.start(context, target));
        } finally {
            meters.close();
        }
    }
}
