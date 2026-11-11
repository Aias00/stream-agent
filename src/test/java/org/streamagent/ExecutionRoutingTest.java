package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.*;
import org.streamagent.worker.model.ModelPipeline;

import reactor.core.publisher.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class ExecutionRoutingTest {
    @Test
    void structuredApiDoesNotSynthesizeJsonAndOrdinaryChatStillSynthesizes() {
        var speech = new AtomicInteger();
        Models models =
                new Models() {
                    public Flux<String> chat(List<Message> messages) {
                        return Flux.just("answer");
                    }

                    public Mono<String> transcribe(byte[] pcm) {
                        return Mono.just("input");
                    }

                    public Flux<byte[]> synthesize(String text) {
                        speech.incrementAndGet();
                        return Flux.empty();
                    }

                    public String mode() {
                        return "compatible";
                    }
                };
        ModelPipeline api;
        ExecutionSelection.enter(new ExecutionSelection(null, null));
        try {
            api = new ModelPipeline(models);
        } finally {
            ExecutionSelection.clear();
        }
        api.output(Flux.just("{\"answer\":\"structured\"}"), (step, state) -> {})
                .collectList()
                .block(Duration.ofSeconds(5));
        assertEquals(
                0,
                speech.get(),
                "Capture API output policy before reactive callbacks leave the worker");
        new ModelPipeline(models)
                .output(Flux.just("ordinary chat"), (step, state) -> {})
                .collectList()
                .block(Duration.ofSeconds(5));
        assertEquals(1, speech.get());
    }

    @Test
    void missingOrDisabledDeploymentRouteNeverFallsBackToDefaultCredentials() {
        var settings = new ModelSettings();
        settings.setMode("compatible");
        settings.setApiKey("default-secret");
        var route = new ModelSettings.Route();
        route.setBaseUrl("https://example.invalid/v1");
        route.setApiKey("route-secret");
        settings.getRoutes().put("private", route);
        var binding =
                new ExecutionSelection.ModelBinding(
                        "binding", 1, "Binding", true, "private", "chosen-model");
        assertEquals("route-secret", settings.forBinding(binding).getApiKey());
        assertEquals("chosen-model", settings.forBinding(binding).getChatModel());
        route.setEnabled(false);
        assertThrows(IllegalStateException.class, () -> settings.forBinding(binding));
        settings.getRoutes().clear();
        assertThrows(IllegalStateException.class, () -> settings.forBinding(binding));
        assertEquals("default-secret", settings.getApiKey());
    }

    @Test
    void gatewayCanDeclareRouteNamesButWorkerRejectsEnabledRoutesWithoutEndpoints() {
        var settings = new ModelSettings();
        settings.getRoutes().put("metadata-only", new ModelSettings.Route());
        settings.validateBudgets();
        assertTrue(settings.routeNames().contains("metadata-only"));
        try (var context =
                new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.registerBean(ModelSettings.class, () -> settings);
            context.registerBean(
                    com.fasterxml.jackson.databind.ObjectMapper.class,
                    () -> new com.fasterxml.jackson.databind.ObjectMapper());
            context.register(org.streamagent.worker.model.ModelConfiguration.class);
            assertThrows(
                    org.springframework.beans.factory.BeanCreationException.class,
                    context::refresh);
        }
    }
}
