package org.streamagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.streamagent.domain.model.AiContentSanitizer;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.worker.model.ModelObservations;
import reactor.core.publisher.SignalType;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ModelObservationsTest {
    final ExecutionTelemetry telemetry=mock(ExecutionTelemetry.class);
    final ExecutionTelemetry.Scope span=mock(ExecutionTelemetry.Scope.class);
    final ObjectMapper json=new ObjectMapper();
    ModelObservations observations(String mode,AiContentSanitizer sanitizer) {
        @SuppressWarnings("unchecked") ObjectProvider<AiContentSanitizer> provider=mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sanitizer);
        when(telemetry.detached(anyString(),anyString(),anyMap())).thenReturn(span);
        return new ModelObservations(telemetry,json,mode,256,provider);
    }
    ModelObservations.Generation start(ModelObservations observations) {
        return observations.start(new ModelObservations.Context("run","session",3,""),"chat","fixture","fixture-provider","PRIVATE_INPUT",Map.of("max_completion_tokens",100));
    }
    @Test void offNeverCapturesContentButRecordsActualUsageAndFirstOutput()throws Exception {
        var sanitizer=mock(AiContentSanitizer.class);var generation=start(observations("off",sanitizer));
        generation.chunk("PRIVATE_OUTPUT");generation.chunk("more");
        generation.usage(json.readTree("{\"prompt_tokens\":12,\"completion_tokens\":7}"));generation.end(SignalType.ON_COMPLETE);generation.end(SignalType.ON_COMPLETE);
        verifyNoInteractions(sanitizer);verify(span,never()).tag(eq("langfuse.observation.input"),anyString());verify(span,never()).tag(eq("langfuse.observation.output"),anyString());
        verify(span).tag("langfuse.observation.usage_details","{\"input\":12,\"output\":7}");
        verify(span,times(1)).tag(eq("langfuse.observation.completion_start_time"),anyString());verify(span,times(1)).close();
        verify(telemetry).detached(eq("agent.model.request"),eq(""),argThat(tags->tags.get("langfuse.observation.type").equals("generation") && tags.get("session.id").equals("session") && tags.get("execution.epoch").equals("3")));
    }
    @Test void redactedModeRequiresExplicitSanitizer() {
        assertThrows(IllegalArgumentException.class,()->observations("redacted",null));
        assertThrows(IllegalArgumentException.class,()->observations("raw",null));
    }
    @Test void sanitizesBeforeTruncatingAndNeverExportsRawText() {
        var generation=start(observations("redacted",(direction,content)->"SAFE".repeat(100)));
        generation.chunk("PRIVATE_OUTPUT");generation.end(SignalType.ON_COMPLETE);
        verify(span).tag("langfuse.observation.input","SAFE".repeat(64));verify(span).tag("langfuse.observation.output","SAFE".repeat(64));
        verify(span).tag("ai.content.input.truncated","true");verify(span).tag("ai.content.output.truncated","true");
    }
    @Test void sanitizerFailureOmitsContentWithoutBreakingModelExecution() {
        var generation=start(observations("redacted",(direction,content)->{throw new IllegalStateException("PRIVATE_ERROR");}));
        assertDoesNotThrow(()->{generation.chunk("PRIVATE_OUTPUT");generation.end(SignalType.ON_COMPLETE);});
        verify(span,never()).tag(eq("langfuse.observation.input"),anyString());verify(span,never()).tag(eq("langfuse.observation.output"),anyString());
        verify(span).tag("ai.content.input.omitted","sanitizer_failed");
    }
    @Test void oversizedOutputIsOmittedInsteadOfRedactingPartialSecrets() {
        var sanitizer=mock(AiContentSanitizer.class);when(sanitizer.sanitize(anyString(),anyString())).thenReturn("SAFE");
        var generation=start(observations("redacted",sanitizer));generation.chunk("x".repeat(16001));generation.end(SignalType.ON_COMPLETE);
        verify(sanitizer,never()).sanitize(eq("output"),anyString());verify(span,never()).tag(eq("langfuse.observation.output"),anyString());
        verify(span).tag("ai.content.output.omitted","size_limit");
    }
    @Test void missingInvalidAndEstimatedUsageAreNotReportedAsActual()throws Exception {
        var generation=start(observations("off",null));
        for(String value:new String[]{"{}","{\"prompt_tokens\":-1,\"completion_tokens\":2}","{\"prompt_tokens\":1.5,\"completion_tokens\":2}","{\"reserved_tokens\":100}"})generation.usage(json.readTree(value));
        generation.end(SignalType.ON_COMPLETE);verify(span,never()).tag(eq("langfuse.observation.usage_details"),anyString());
    }
    @Test void failureAndCancellationAreDistinctAndErrorsRemainErrors() {
        var generation=start(observations("off",null));var failure=new IllegalStateException("PRIVATE_PROVIDER_ERROR");
        generation.error(failure);generation.end(SignalType.CANCEL);
        verify(span).error("model_failed",failure);verify(span).tag("langfuse.observation.level","ERROR");verify(span,never()).cancelled();
        reset(span);generation=start(observations("off",null));generation.end(SignalType.CANCEL);
        verify(span).cancelled();verify(span).tag("langfuse.observation.level","WARNING");
    }
}
