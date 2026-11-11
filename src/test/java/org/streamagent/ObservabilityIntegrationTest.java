package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.streamagent.infrastructure.observability.TaskMetrics;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:observability;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.admin.key=integration-admin",
            "management.prometheus.metrics.export.enabled=true"
        })
@Import(ObservabilityIntegrationTest.Spans.class)
class ObservabilityIntegrationTest {
    @TestConfiguration
    static class Spans {
        @Bean
        Collector testSpans() {
            return new Collector();
        }
    }

    static class Collector implements SpanProcessor {
        final Queue<SpanData> spans = new ConcurrentLinkedQueue<>();

        public void onStart(Context parent, ReadWriteSpan span) {}

        public boolean isStartRequired() {
            return false;
        }

        public void onEnd(ReadableSpan span) {
            spans.add(span.toSpanData());
        }

        public boolean isEndRequired() {
            return true;
        }
    }

    @LocalServerPort int port;
    @Autowired Collector spans;
    @Autowired TaskMetrics metrics;
    @Autowired MeterRegistry meters;

    HttpResponse<String> get(String path, Map<String, String> headers) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        headers.forEach(request::header);
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void tracesSurviveAsyncQueueAndDurableMetricsIgnoreDuplicateDelivery() throws Exception {
        try (var peer = new WirePeer(port)) {
            var command = peer.text("可观测性");
            peer.await("generation.completed");
            await().atMost(Duration.ofSeconds(3))
                    .untilAsserted(
                            () -> {
                                assertTrue(
                                        meters.get("agent.operations")
                                                        .tags(
                                                                "operation",
                                                                "task.transition",
                                                                "outcome",
                                                                "completed")
                                                        .counter()
                                                        .count()
                                                >= 1);
                                assertTrue(
                                        meters.get("agent.operations")
                                                        .tags(
                                                                "operation",
                                                                "worker.recovery.scan",
                                                                "outcome",
                                                                "success")
                                                        .counter()
                                                        .count()
                                                >= 1);
                                assertTrue(
                                        spans.spans.stream()
                                                .anyMatch(
                                                        s ->
                                                                s.getName()
                                                                        .equals(
                                                                                "worker.recovery.scan")));
                            });
            double createdTransitions =
                    meters.get("agent.operations")
                            .tags("operation", "task.transition", "outcome", "created")
                            .counter()
                            .count();
            var headers =
                    Map.of(
                            "Authorization",
                            "Bearer " + peer.credentials.path("resume_token").asText(),
                            "X-Client-Stream",
                            peer.credentials.path("client_stream_id").asText());
            String path =
                    "/api/sessions/" + peer.credentials.path("session_id").asText() + "/metrics";
            JsonNode before = WirePeer.JSON.readTree(get(path, headers).body());
            var run = before.path("runs").get(0);
            String traceParent = run.path("trace_parent").asText();
            assertTrue(
                    org.streamagent.infrastructure.observability.ExecutionTelemetry.validParent(
                            traceParent));
            String traceId = traceParent.split("-")[1], parentId = traceParent.split("-")[2];
            assertTrue(run.path("started_at").asLong() >= run.path("created_at").asLong());
            assertTrue(run.path("first_output_at").asLong() >= run.path("started_at").asLong());
            assertTrue(run.path("finished_at").asLong() >= run.path("first_output_at").asLong());
            assertTrue(run.path("text_characters").asLong() > 0);
            await().atMost(Duration.ofSeconds(3))
                    .until(
                            () ->
                                    spans.spans.stream()
                                            .anyMatch(
                                                    s ->
                                                            s.getName().equals("agent.run")
                                                                    && s.getTraceId()
                                                                            .equals(traceId)));
            var runSpan =
                    spans.spans.stream()
                            .filter(
                                    s ->
                                            s.getName().equals("agent.run")
                                                    && s.getTraceId().equals(traceId))
                            .findFirst()
                            .orElseThrow();
            assertEquals(parentId, runSpan.getParentSpanId());
            assertTrue(
                    spans.spans.stream()
                            .anyMatch(
                                    s ->
                                            s.getName().equals("agent.gateway.command")
                                                    && s.getTraceId().equals(traceId)));
            assertTrue(
                    spans.spans.stream()
                            .anyMatch(
                                    s ->
                                            s.getName().equals("agent.stage.llm")
                                                    && s.getTraceId().equals(traceId)));
            peer.acks.clear();
            peer.raw(command);
            assertEquals("duplicate", peer.acks.poll(3, TimeUnit.SECONDS).path("text").asText());
            JsonNode after = WirePeer.JSON.readTree(get(path, headers).body());
            assertEquals(before, after);
            assertEquals(
                    createdTransitions,
                    meters.get("agent.operations")
                            .tags("operation", "task.transition", "outcome", "created")
                            .counter()
                            .count());
            await().atMost(Duration.ofSeconds(12))
                    .untilAsserted(
                            () -> {
                                metrics.collect();
                                assertTrue(
                                        meters.find("agent.tasks.persisted")
                                                        .tag("status", "COMPLETED")
                                                        .gauge()
                                                        .value()
                                                >= 1);
                            });
            assertEquals(
                    401,
                    get(
                                    path,
                                    Map.of(
                                            "Authorization",
                                            "Bearer wrong",
                                            "X-Client-Stream",
                                            peer.credentials.path("client_stream_id").asText()))
                            .statusCode());
            assertEquals(401, get("/api/admin/tasks/summary", Map.of()).statusCode());
            assertEquals(
                    200,
                    get("/api/admin/tasks/summary", Map.of("X-Admin-Key", "integration-admin"))
                            .statusCode());
            assertEquals(
                    400,
                    get(
                                    "/api/admin/tasks/summary?since=-1",
                                    Map.of("X-Admin-Key", "integration-admin"))
                            .statusCode());
            var scrape = get("/actuator/prometheus", Map.of());
            assertEquals(200, scrape.statusCode());
            assertTrue(scrape.body().contains("agent_tasks_persisted"));
            for (var meter : meters.getMeters())
                for (var tag : meter.getId().getTags())
                    assertFalse(
                            Set.of("run.id", "session.id", "command.id", "trace.id")
                                    .contains(tag.getKey()));
        }
    }
}
