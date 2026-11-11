package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.context.annotation.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.*;

import java.time.Duration;
import java.util.List;

@Configuration
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
public class ModelConfiguration {
    @Bean
    Models models(
            ModelSettings settings,
            ObjectMapper mapper,
            org.springframework.beans.factory.ObjectProvider<ModelObservations> observations,
            ModelCapacity capacity) {
        settings.getRoutes()
                .values()
                .forEach(
                        route -> {
                            if (route.isEnabled() && route.getBaseUrl().isBlank())
                                throw new IllegalArgumentException(
                                        "enabled worker model routes require an endpoint");
                        });
        return new RoutingModels(
                defaultModels(settings, mapper, observations.getIfAvailable(), capacity),
                settings,
                mapper,
                observations.getIfAvailable(),
                capacity);
    }

    private Models defaultModels(
            ModelSettings settings,
            ObjectMapper mapper,
            ModelObservations observations,
            ModelCapacity capacity) {
        if (settings.getMode().equals("compatible"))
            return new CompatibleModels(settings, mapper, observations, capacity);
        if (!settings.getMode().equals("fake"))
            throw new IllegalArgumentException("agent.models.mode must be fake or compatible");
        return new Models() {
            @Override
            public boolean replaySafeBeforeModelAdmission() {
                return true;
            }

            public Flux<String> chat(List<Message> messages) {
                String answer =
                        "这是模拟 Agent 的流式回复。你输入了："
                                + messages.getLast().content()
                                + "。配置兼容接口后即可使用真实模型。";
                var parts = new java.util.ArrayList<String>();
                for (int i = 0; i < answer.length(); ) {
                    int end =
                            answer.offsetByCodePoints(
                                    i, Math.min(3, answer.codePointCount(i, answer.length())));
                    parts.add(answer.substring(i, end));
                    i = end;
                }
                return Flux.fromIterable(parts).delayElements(Duration.ofMillis(60));
            }

            public Mono<String> transcribe(byte[] pcm) {
                return Mono.just("[模拟 ASR：收到 " + pcm.length + " 字节 PCM；尚未识别真实语音]");
            }

            public Flux<byte[]> synthesize(String text) {
                return Flux.empty();
            }

            public String mode() {
                return "fake";
            }
        };
    }
}
