package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.model.*;

import reactor.core.publisher.*;

import java.util.List;

/** Select on the owning worker before reactive execution; no thread-local lookup in callbacks. */
public final class RoutingModels implements Models {
    private final Models fallback;
    private final ModelSettings settings;
    private final ObjectMapper json;
    private final ModelObservations observations;
    private final ModelCapacity capacity;

    public RoutingModels(
            Models fallback,
            ModelSettings settings,
            ObjectMapper json,
            ModelObservations observations) {
        this(fallback, settings, json, observations, null);
    }

    public RoutingModels(
            Models fallback,
            ModelSettings settings,
            ObjectMapper json,
            ModelObservations observations,
            ModelCapacity capacity) {
        this.fallback = fallback;
        this.settings = settings;
        this.json = json;
        this.observations = observations;
        this.capacity = capacity;
    }

    @Override
    public boolean replaySafeBeforeModelAdmission() {
        var execution = ExecutionSelection.current();
        return execution != null && execution.model() != null
                || fallback.replaySafeBeforeModelAdmission();
    }

    private Models selected() {
        var execution = ExecutionSelection.current();
        return execution == null || execution.model() == null
                ? fallback
                : new CompatibleModels(
                        settings.forBinding(execution.model()), json, observations, capacity);
    }

    @Override
    public boolean inputFits(List<Message> messages, List<ToolSpec> tools) {
        return selected().inputFits(messages, tools);
    }

    public Flux<ChatChunk> finalAnswer(List<Message> messages, List<ToolSpec> tools) {
        return selected().finalAnswer(messages, tools);
    }

    public Flux<String> chat(List<Message> messages) {
        return selected().chat(messages);
    }

    public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
        return selected().chat(messages, tools);
    }

    public Mono<String> transcribe(byte[] pcm) {
        return fallback.transcribe(pcm);
    }

    public Flux<byte[]> synthesize(String text) {
        return fallback.synthesize(text);
    }

    @Override
    public Models forSpeech(org.streamagent.domain.conversation.SpeechPolicy policy) {
        if (policy == null) return this;
        if (policy.audio() && !settings.isTtsEnabled())
            throw new IllegalStateException("speech output disabled by deployment");
        final Models recognition = policy.asr() == null ? null : media(policy.asr(), policy, true);
        final Models speech = policy.tts() == null ? null : media(policy.tts(), policy, false);
        return new Models() {
            public Flux<String> chat(List<Message> messages) {
                return RoutingModels.this.chat(messages);
            }

            public Mono<String> transcribe(byte[] pcm) {
                return recognition == null
                        ? Mono.error(new IllegalStateException("speech input is not published"))
                        : recognition
                                .transcribe(pcm)
                                .timeout(java.time.Duration.ofSeconds(policy.totalSeconds()));
            }

            public Flux<byte[]> synthesize(String text) {
                return !policy.audio()
                        ? Flux.empty()
                        : speech.synthesize(text)
                                .takeUntilOther(
                                        Mono.delay(
                                                        java.time.Duration.ofSeconds(
                                                                policy.totalSeconds()))
                                                .flatMap(
                                                        tick ->
                                                                Mono.error(
                                                                        new java.util.concurrent
                                                                                .TimeoutException(
                                                                                "speech total"
                                                                                    + " deadline"
                                                                                    + " exceeded"))));
            }

            public String mode() {
                return RoutingModels.this.mode();
            }
        };
    }

    private Models media(
            ExecutionSelection.ModelBinding binding,
            org.streamagent.domain.conversation.SpeechPolicy policy,
            boolean asr) {
        var configured = settings.forBinding(binding);
        if (!configured.getProtocol().equals("openai-chat"))
            throw new IllegalArgumentException("speech requires openai-chat route");
        configured.setSpeechTimeouts(
                policy.firstPacketSeconds(), policy.idleSeconds(), policy.totalSeconds());
        if (asr) configured.setAsrModel(binding.model());
        else {
            configured.setTtsEnabled(true);
            configured.setTtsModel(binding.model());
            configured.setVoice(policy.voice());
            configured.setSpeechSpeed(policy.speed());
        }
        return new CompatibleModels(configured, json, observations, capacity);
    }

    public String mode() {
        var execution = ExecutionSelection.current();
        return execution == null || execution.model() == null ? fallback.mode() : "compatible";
    }
}
