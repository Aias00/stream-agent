package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.Skills;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.worker.execution.NativeAgentRuntime;
import org.streamagent.worker.model.CompatibleModels;
import org.streamagent.worker.model.RoutingModels;
import org.streamagent.worker.tools.AgentTools;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

class ModelAdmissionReplaySafetyTest {
    private static final ToolSettings TOOLS =
            new ToolSettings(false, false, List.of(), 8, 3, 20000, 8000, 24000, "");

    private static class UntrustedModels implements Models {
        public Flux<String> chat(List<Message> messages) {
            throw new AssertionError("must not call model during eligibility");
        }

        public Mono<String> transcribe(byte[] audio) {
            throw new AssertionError("must not transcribe during eligibility");
        }

        public Flux<byte[]> synthesize(String text) {
            throw new AssertionError("must not synthesize during eligibility");
        }

        public String mode() {
            throw new AssertionError("must not inspect unknown model mode during eligibility");
        }
    }

    private static CompatibleModels compatible() {
        var settings = new ModelSettings();
        settings.setBaseUrl("http://127.0.0.1:1/v1");
        settings.setChatModel("fixture");
        return new CompatibleModels(settings, new ObjectMapper());
    }

    private static ToolRegistry registry() {
        return new ToolRegistry(TOOLS, null, null, null, new ObjectMapper());
    }

    private static AgentTools tools(Models models, ToolRegistry registry) {
        return new AgentTools(models, registry, null, TOOLS, null, null, null, null);
    }

    @Test
    void customModelsAreUnsafeByDefaultWithoutInvokingTheirOperations() {
        assertFalse(new UntrustedModels().replaySafeBeforeModelAdmission());
        assertTrue(compatible().replaySafeBeforeModelAdmission());
        assertFalse(tools(new UntrustedModels(), registry()).replaySafeBeforeModelAdmission());
    }

    @Test
    void routingChecksOnlyTheAdapterActuallySelectedForTheRun() {
        var routing =
                new RoutingModels(
                        new UntrustedModels(), new ModelSettings(), new ObjectMapper(), null);
        assertFalse(routing.replaySafeBeforeModelAdmission());
        ExecutionSelection.enter(
                new ExecutionSelection(
                        new ExecutionSelection.ModelBinding(
                                "fixture", 1, "Fixture", true, "default", "fixture"),
                        null));
        try {
            assertTrue(routing.replaySafeBeforeModelAdmission());
        } finally {
            ExecutionSelection.clear();
        }
        assertFalse(routing.replaySafeBeforeModelAdmission());
        assertTrue(
                new RoutingModels(compatible(), new ModelSettings(), new ObjectMapper(), null)
                        .replaySafeBeforeModelAdmission());
    }

    @Test
    void nativeRuntimeMustCheckItsConcreteToolsRegistryAndSkills() {
        var models = compatible();
        var tools = tools(models, registry());
        var runtime = new NativeAgentRuntime(tools, null);
        assertTrue(runtime.replaySafeBeforeModelAdmission());
        var skills = mock(Skills.class);
        ReflectionTestUtils.setField(tools, "skills", skills);
        assertFalse(runtime.replaySafeBeforeModelAdmission());
        verify(skills).replaySafeBeforeModelAdmission();
        verifyNoMoreInteractions(skills);
        when(skills.replaySafeBeforeModelAdmission()).thenReturn(true);
        assertTrue(runtime.replaySafeBeforeModelAdmission());

        var customTools =
                new AgentTools(models, registry(), null, TOOLS, null, null, null, null) {};
        assertFalse(new NativeAgentRuntime(customTools, null).replaySafeBeforeModelAdmission());
        var customRegistry = new ToolRegistry(TOOLS, null, null, null, new ObjectMapper()) {};
        assertFalse(
                new NativeAgentRuntime(tools(models, customRegistry), null)
                        .replaySafeBeforeModelAdmission());
    }
}
