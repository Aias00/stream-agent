package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.ExecutionSelection.ModelBinding;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.execution.NativeAgentRuntime;

import java.util.*;

class WorkerExecutionCapabilitiesTest {
    private static AgentRuntime nativeRuntime() {
        return new NativeAgentRuntime(mock(AgentTools.class), mock(DurableStore.class));
    }

    @Test
    void unhealthySandboxDoesNotBlockAnOrdinaryTask() {
        var tools = mock(ToolRegistry.class);
        var backend = mock(SandboxBackend.class);
        var frozen = new ApiAccess.Definition(null, null, null);
        when(tools.supports(frozen)).thenReturn(true);
        assertTrue(
                new WorkerExecutionCapabilities(tools, backend, null, nativeRuntime())
                        .supports(frozen));
        verifyNoInteractions(backend);
    }

    @Test
    void incompatibleToolContractIsSkippedWithoutAnyBackendProbe() {
        var tools = mock(ToolRegistry.class);
        var backend = mock(SandboxBackend.class);
        var frozen =
                SandboxToolPolicyTest.publication(
                        SandboxToolPolicyTest.contract(SandboxToolPolicyTest.policy()));
        assertFalse(
                new WorkerExecutionCapabilities(tools, backend, null, nativeRuntime())
                        .supports(frozen));
        verifyNoInteractions(backend);
    }

    @Test
    void sandboxRecoversUsingOnlyTheCachedBackendAvailability() {
        var tools = mock(ToolRegistry.class);
        var backend = mock(SandboxBackend.class);
        var frozen =
                SandboxToolPolicyTest.publication(
                        SandboxToolPolicyTest.contract(SandboxToolPolicyTest.policy()));
        when(tools.supports(frozen)).thenReturn(true);
        when(backend.ready()).thenReturn(false, true);
        var capabilities = new WorkerExecutionCapabilities(tools, backend, null, nativeRuntime());
        assertFalse(capabilities.supports(frozen));
        assertTrue(capabilities.supports(frozen));
        verify(backend, times(2)).ready();
        verifyNoMoreInteractions(backend);
    }

    @Test
    void missingProcessorVersionSkipsTheFrozenTaskWithoutCheckingSandbox() {
        var tools = mock(ToolRegistry.class);
        var backend = mock(SandboxBackend.class);
        var frozen =
                SandboxToolPolicyTest.publication(
                        SandboxToolPolicyTest.contract(SandboxToolPolicyTest.policy()));
        var plan =
                new org.streamagent.domain.execution.ProcessorPlan(
                        java.util.List.of(
                                new org.streamagent.domain.execution.ProcessorPlan.Binding(
                                        org.streamagent.domain.execution.ProcessorPlan.Kind.RESULT,
                                        "result.required-fields",
                                        "1",
                                        new com.fasterxml.jackson.databind.ObjectMapper()
                                                .createObjectNode())));
        when(frozen.agent().processors()).thenReturn(plan);
        when(tools.supports(frozen)).thenReturn(true);
        var processors = mock(org.streamagent.domain.execution.ExecutionProcessors.class);
        assertFalse(
                new WorkerExecutionCapabilities(tools, backend, processors, nativeRuntime())
                        .supports(frozen));
        verify(processors).supports(plan);
        verifyNoInteractions(backend);
    }

    @Test
    void installedProcessorsDoNotImplyTheActualRuntimeExecutesTheirHooks() {
        var tools = mock(ToolRegistry.class);
        var backend = mock(SandboxBackend.class);
        var processors = mock(ExecutionProcessors.class);
        var frozen =
                SandboxToolPolicyTest.publication(
                        SandboxToolPolicyTest.contract(SandboxToolPolicyTest.policy()));
        when(tools.supports(frozen)).thenReturn(true);
        when(processors.supports(any())).thenReturn(true);
        when(backend.ready()).thenReturn(true);
        AgentRuntime runtime = runtime(AgentRuntime.NATIVE_DESCRIPTOR);
        for (var kind : ProcessorPlan.Kind.values()) {
            var plan =
                    new ProcessorPlan(
                            List.of(
                                    new ProcessorPlan.Binding(
                                            kind,
                                            "fixture",
                                            "1",
                                            new com.fasterxml.jackson.databind.ObjectMapper()
                                                    .createObjectNode())));
            when(frozen.agent().processors()).thenReturn(plan);
            boolean hostOwned =
                    kind == ProcessorPlan.Kind.CONTEXT || kind == ProcessorPlan.Kind.RESULT;
            assertEquals(
                    hostOwned,
                    new WorkerExecutionCapabilities(tools, backend, processors, runtime)
                            .supports(frozen),
                    kind.name());
        }
        assertTrue(
                runtime.supportedProcessorKinds().isEmpty(),
                "external adapters default to no runtime-owned hooks");
    }

    @Test
    void aDifferentEngineCannotSilentlyReceivePublicationsWhichImplicitlySelectNative() {
        var tools = mock(ToolRegistry.class);
        var backend = mock(SandboxBackend.class);
        var frozen = new ApiAccess.Definition(null, null, null);
        when(tools.supports(frozen)).thenReturn(true);
        for (var descriptor :
                List.of(
                        new AgentRuntime.Descriptor(
                                "another",
                                "1",
                                Set.of(),
                                AgentRuntime.NATIVE_DESCRIPTOR.capabilities()),
                        new AgentRuntime.Descriptor(
                                "native",
                                "2",
                                Set.of(),
                                AgentRuntime.NATIVE_DESCRIPTOR.capabilities()),
                        new AgentRuntime.Descriptor(
                                "native",
                                "1",
                                Set.of(),
                                new AgentRuntime.Capabilities(
                                        true, false, true, true, false, false, false))))
            assertFalse(
                    new WorkerExecutionCapabilities(tools, backend, null, runtime(descriptor))
                            .supports(frozen));
        assertFalse(
                new WorkerExecutionCapabilities(tools, backend).supports(frozen),
                "an unspecified runtime is not assumed to be native");
        verifyNoInteractions(backend);
    }

    @Test
    void runtimeMustDeclareToolCallingForAToolPublication() {
        var tools = mock(ToolRegistry.class);
        var backend = mock(SandboxBackend.class);
        var frozen =
                SandboxToolPolicyTest.publication(
                        SandboxToolPolicyTest.contract(SandboxToolPolicyTest.policy()));
        when(tools.supports(frozen)).thenReturn(true);
        var noTools =
                new AgentRuntime.Descriptor(
                        "native",
                        "1",
                        Set.of(),
                        new AgentRuntime.Capabilities(
                                true, true, true, false, false, false, false));
        assertFalse(
                new WorkerExecutionCapabilities(tools, backend, null, runtime(noTools))
                        .supports(frozen));
        verifyNoInteractions(backend);
        var plain = new ApiAccess.Definition(null, null, null);
        when(tools.supports(plain)).thenReturn(true);
        assertTrue(
                new WorkerExecutionCapabilities(tools, backend, null, runtime(noTools))
                        .supports(plain));
    }

    @Test
    void frozenDefaultModelRequiresCompatibleModeAndAnExecutableEndpointWithoutProbing() {
        var tools = mock(ToolRegistry.class);
        var backend = mock(SandboxBackend.class);
        var frozen =
                new ApiAccess.Definition(
                        null,
                        null,
                        null,
                        new ModelBinding("bound", 1, "Bound", true, "default", "fixture"),
                        null);
        when(tools.supports(frozen)).thenReturn(true);
        var settings = new ModelSettings();
        var capabilities =
                new WorkerExecutionCapabilities(tools, backend, null, nativeRuntime(), settings);
        assertFalse(
                capabilities.supports(frozen),
                "fake-mode worker cannot execute a compatible binding");
        settings.setMode("compatible");
        for (String endpoint :
                List.of(
                        "",
                        "relative/path",
                        "ftp://model.invalid",
                        "https://user:secret@model.invalid",
                        "https://model.invalid?query=1",
                        "https://model.invalid#fragment")) {
            settings.setBaseUrl(endpoint);
            assertFalse(capabilities.supports(frozen), endpoint);
        }
        settings.setBaseUrl("https://model.invalid/v1");
        assertTrue(capabilities.supports(frozen));
        settings.setProtocol("unsupported");
        assertFalse(capabilities.supports(frozen));
        assertFalse(
                new WorkerExecutionCapabilities(tools, backend, null, nativeRuntime())
                        .supports(frozen),
                "embedders must supply route configuration for model-bound tasks");
        verifyNoInteractions(backend);
    }

    private static AgentRuntime runtime(AgentRuntime.Descriptor descriptor) {
        return new AgentRuntime() {
            public Descriptor descriptor() {
                return descriptor;
            }

            public Conversation open(
                    ExecutionContext context,
                    List<org.streamagent.domain.model.Models.Message> messages) {
                throw new AssertionError("availability cannot execute the runtime");
            }
        };
    }
}
