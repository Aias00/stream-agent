package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.streamagent.domain.model.AiContentSanitizer;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.worker.model.ModelObservations;

import reactor.core.publisher.SignalType;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

class ModelObservationsTest {
    final ExecutionTelemetry telemetry = mock(ExecutionTelemetry.class);
    final ExecutionTelemetry.Scope span = mock(ExecutionTelemetry.Scope.class);
    final ObjectMapper json = new ObjectMapper();

    ModelObservations observations(String mode, AiContentSanitizer sanitizer) {
        @SuppressWarnings("unchecked")
        ObjectProvider<AiContentSanitizer> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sanitizer);
        when(telemetry.detached(anyString(), anyString(), anyMap())).thenReturn(span);
        return new ModelObservations(telemetry, json, mode, 256, provider);
    }

    ModelObservations.Generation start(ModelObservations observations) {
        return observations.start(
                new ModelObservations.Context("run", "session", 3, ""),
                "chat",
                "fixture",
                "fixture-provider",
                "PRIVATE_INPUT",
                Map.of("max_completion_tokens", 100));
    }

    @Test
    void responseBoundariesAreOncePerRequestAndLateOrEmptyTextDoesNotInventTtft() {
        var generation = start(observations("off", null));
        generation.headers();
        generation.headers();
        generation.frame();
        generation.frame();
        generation.chunk("");
        verify(telemetry, never())
                .modelResponse(eq(ExecutionTelemetry.ModelResponseStage.FIRST_TEXT), anyLong());
        generation.chunk("first");
        generation.chunk("second");
        generation.end(SignalType.ON_COMPLETE);
        generation.headers();
        generation.frame();
        generation.chunk("late");
        for (var stage : ExecutionTelemetry.ModelResponseStage.values())
            verify(telemetry, times(1)).modelResponse(eq(stage), longThat(n -> n >= 0));
        verify(span, times(1))
                .tag(eq("langfuse.observation.metadata.response_headers_ms"), anyString());
        verify(span, times(1))
                .tag(eq("langfuse.observation.metadata.response_first_frame_ms"), anyString());
        verify(span, times(1))
                .tag(eq("langfuse.observation.metadata.response_first_text_ms"), anyString());
    }

    @Test
    void postTextGenerationSeparatesOutcomesAndDoesNotInventSamplesForEmptyResponses() {
        var generation = start(observations("off", null));
        generation.chunk("");
        generation.end(SignalType.ON_COMPLETE);
        verify(telemetry, never()).modelGeneration(any(), anyLong());
        generation = start(observations("off", null));
        generation.chunk("text");
        generation.completed();
        generation.end(SignalType.CANCEL);
        generation.end(SignalType.ON_COMPLETE);
        verify(telemetry, times(1))
                .modelGeneration(
                        eq(ExecutionTelemetry.ModelGenerationOutcome.SUCCESS),
                        longThat(n -> n >= 0));
        generation = start(observations("off", null));
        generation.chunk("partial");
        generation.end(SignalType.CANCEL);
        verify(telemetry, times(1))
                .modelGeneration(
                        eq(ExecutionTelemetry.ModelGenerationOutcome.CANCELLED),
                        longThat(n -> n >= 0));
        generation = start(observations("off", null));
        generation.chunk("partial");
        generation.error(new IllegalStateException("private failure"));
        generation.end(SignalType.CANCEL);
        verify(telemetry, times(1))
                .modelGeneration(
                        eq(ExecutionTelemetry.ModelGenerationOutcome.ERROR), longThat(n -> n >= 0));
    }

    @Test
    void asynchronousRequestsRetainTheirOwnImmutableTaskMetadata() throws Exception {
        var observations = observations("off", null);
        ModelObservations.Context first, second;
        var tags = new HashMap<>(Map.of("api.task_id", "task-one", "api.client_id", "client-one"));
        try (var ignored = ExecutionTelemetry.withCorrelation(tags)) {
            first = new ModelObservations.Context("run-one", "session-one", 3, "");
            tags.put("api.task_id", "mutated");
        }
        try (var ignored =
                ExecutionTelemetry.withCorrelation(
                        Map.of("api.task_id", "task-two", "api.client_id", "client-two"))) {
            second = new ModelObservations.Context("run-two", "session-two", 4, "");
        }
        assertTrue(ExecutionTelemetry.correlation().isEmpty());
        assertThrows(
                UnsupportedOperationException.class,
                () -> first.correlation().put("api.task_id", "wrong"));
        try (var executor = Executors.newSingleThreadExecutor()) {
            executor.submit(
                            () -> {
                                try (var ignored =
                                        ExecutionTelemetry.withCorrelation(
                                                Map.of("api.task_id", "other-thread"))) {
                                    observations
                                            .start(
                                                    first,
                                                    "chat",
                                                    "fixture",
                                                    "provider",
                                                    null,
                                                    Map.of())
                                            .end(SignalType.ON_COMPLETE);
                                    observations
                                            .start(
                                                    second,
                                                    "chat",
                                                    "fixture",
                                                    "provider",
                                                    null,
                                                    Map.of())
                                            .end(SignalType.ON_COMPLETE);
                                }
                            })
                    .get(5, TimeUnit.SECONDS);
        }
        verify(telemetry)
                .detached(
                        eq("agent.model.request"),
                        eq(""),
                        argThat(
                                attributes ->
                                        "task-one".equals(attributes.get("api.task_id"))
                                                && "client-one"
                                                        .equals(attributes.get("api.client_id"))
                                                && "run-one".equals(attributes.get("run.id"))));
        verify(telemetry)
                .detached(
                        eq("agent.model.request"),
                        eq(""),
                        argThat(
                                attributes ->
                                        "task-two".equals(attributes.get("api.task_id"))
                                                && "client-two"
                                                        .equals(attributes.get("api.client_id"))
                                                && "run-two".equals(attributes.get("run.id"))));
        assertTrue(ExecutionTelemetry.correlation().isEmpty());
    }

    @Test
    void onlyNonemptyChatTextCountsTowardTtftAndTrackerSurvivesContextPropagation() {
        var registry = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var timing =
                new org.streamagent.infrastructure.observability.FirstOutputTelemetry(registry)
                        .track("run", "session", 3, "");
        var context = new ModelObservations.Context("run", "session", 3, "", "agent", 2, timing);
        var observations = observations("off", null);
        var toolOnly = observations.start(context, "chat", "fixture", "provider", null, Map.of());
        toolOnly.first();
        toolOnly.chunk("");
        toolOnly.end(SignalType.ON_COMPLETE);
        var asr = observations.start(context, "asr", "fixture", "provider", null, Map.of());
        asr.chunk("transcript");
        asr.end(SignalType.ON_COMPLETE);
        assertEquals(
                0,
                registry.get("agent.first.output.latency")
                        .tag("stage", "model_first_text")
                        .timer()
                        .count());
        var chat = observations.start(context, "chat", "fixture", "provider", null, Map.of());
        chat.chunk("text");
        chat.chunk("more");
        chat.end(SignalType.ON_COMPLETE);
        chat.chunk("late");
        assertEquals(
                1,
                registry.get("agent.first.output.latency")
                        .tag("stage", "model_first_text")
                        .timer()
                        .count());
        assertEquals(
                0,
                registry.get("agent.first.output.latency")
                        .tag("stage", "first_text_to_commit")
                        .timer()
                        .count());
        timing.committed();
        timing.committed();
        assertEquals(
                1,
                registry.get("agent.first.output.latency")
                        .tag("stage", "first_text_to_commit")
                        .timer()
                        .count());
    }

    @Test
    void offNeverCapturesContentButRecordsActualUsageAndFirstOutput() throws Exception {
        var sanitizer = mock(AiContentSanitizer.class);
        var generation = start(observations("off", sanitizer));
        generation.chunk("PRIVATE_OUTPUT");
        generation.chunk("more");
        generation.usage(json.readTree("{\"prompt_tokens\":12,\"completion_tokens\":7}"));
        generation.end(SignalType.ON_COMPLETE);
        generation.end(SignalType.ON_COMPLETE);
        verifyNoInteractions(sanitizer);
        verify(span, never()).tag(eq("langfuse.observation.input"), anyString());
        verify(span, never()).tag(eq("langfuse.observation.output"), anyString());
        verify(span).tag("langfuse.observation.usage_details", "{\"input\":12,\"output\":7}");
        verify(span, times(1)).tag(eq("langfuse.observation.completion_start_time"), anyString());
        verify(span, times(1)).close();
        verify(span, times(1))
                .tag(
                        eq("langfuse.observation.metadata.provider_request_duration_ms"),
                        argThat(value -> Double.parseDouble(value) >= 0));
        verify(telemetry)
                .detached(
                        eq("agent.model.request"),
                        eq(""),
                        argThat(
                                tags ->
                                        tags.get("langfuse.observation.type").equals("generation")
                                                && tags.get("session.id").equals("session")
                                                && tags.get("execution.epoch").equals("3")));
    }

    @Test
    void redactedModeRequiresExplicitSanitizer() {
        assertThrows(IllegalArgumentException.class, () -> observations("redacted", null));
        assertThrows(IllegalArgumentException.class, () -> observations("raw", null));
    }

    @Test
    void sanitizesBeforeTruncatingAndNeverExportsRawText() {
        var generation =
                start(observations("redacted", (direction, content) -> "SAFE".repeat(100)));
        generation.chunk("PRIVATE_OUTPUT");
        generation.end(SignalType.ON_COMPLETE);
        verify(span).tag("langfuse.observation.input", "SAFE".repeat(64));
        verify(span).tag("langfuse.observation.output", "SAFE".repeat(64));
        verify(span).tag("ai.content.input.truncated", "true");
        verify(span).tag("ai.content.output.truncated", "true");
    }

    @Test
    void sanitizerFailureOmitsContentWithoutBreakingModelExecution() {
        var generation =
                start(
                        observations(
                                "redacted",
                                (direction, content) -> {
                                    throw new IllegalStateException("PRIVATE_ERROR");
                                }));
        assertDoesNotThrow(
                () -> {
                    generation.chunk("PRIVATE_OUTPUT");
                    generation.end(SignalType.ON_COMPLETE);
                });
        verify(span, never()).tag(eq("langfuse.observation.input"), anyString());
        verify(span, never()).tag(eq("langfuse.observation.output"), anyString());
        verify(span).tag("ai.content.input.omitted", "sanitizer_failed");
    }

    @Test
    void oversizedOutputIsOmittedInsteadOfRedactingPartialSecrets() {
        var sanitizer = mock(AiContentSanitizer.class);
        when(sanitizer.sanitize(anyString(), anyString())).thenReturn("SAFE");
        var generation = start(observations("redacted", sanitizer));
        generation.chunk("x".repeat(16001));
        generation.end(SignalType.ON_COMPLETE);
        verify(sanitizer, never()).sanitize(eq("output"), anyString());
        verify(span, never()).tag(eq("langfuse.observation.output"), anyString());
        verify(span).tag("ai.content.output.omitted", "size_limit");
    }

    @Test
    void missingInvalidAndEstimatedUsageAreNotReportedAsActual() throws Exception {
        var generation = start(observations("off", null));
        for (String value :
                new String[] {
                    "{}",
                    "{\"prompt_tokens\":-1,\"completion_tokens\":2}",
                    "{\"prompt_tokens\":1.5,\"completion_tokens\":2}",
                    "{\"reserved_tokens\":100}"
                }) generation.usage(json.readTree(value));
        generation.end(SignalType.ON_COMPLETE);
        verify(span, never()).tag(eq("langfuse.observation.usage_details"), anyString());
    }

    @Test
    void failureAndCancellationAreDistinctAndErrorsRemainErrors() {
        var generation = start(observations("off", null));
        var failure = new IllegalStateException("PRIVATE_PROVIDER_ERROR");
        generation.error(failure);
        generation.end(SignalType.CANCEL);
        verify(span).error("model_failed", failure);
        verify(span).tag("langfuse.observation.level", "ERROR");
        verify(span, never()).cancelled();
        reset(span);
        generation = start(observations("off", null));
        generation.end(SignalType.CANCEL);
        verify(span).cancelled();
        verify(span).tag("langfuse.observation.level", "WARNING");
    }

    @Test
    void downstreamCleanupAfterValidatedCompletionIsNotReportedAsProviderCancellation() {
        var generation = start(observations("off", null));
        generation.chunk("complete");
        generation.completed();
        generation.end(SignalType.CANCEL);
        verify(span, never()).cancelled();
        verify(span, never()).tag("langfuse.observation.level", "WARNING");
        verify(span).close();
        reset(span);
        generation = start(observations("off", null));
        generation.completed();
        var failure = new IllegalStateException("after completion validation");
        generation.error(failure);
        generation.end(SignalType.CANCEL);
        verify(span).error("model_failed", failure);
        verify(span).tag("langfuse.observation.level", "ERROR");
    }
}
