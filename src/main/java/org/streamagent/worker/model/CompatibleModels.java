package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.*;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.*;
import reactor.netty.http.client.HttpClient;

import java.nio.*;
import java.time.Duration;
import java.util.*;

/** Configurable Chat Completions / transcription / speech compatibility contract. */
public final class CompatibleModels implements Models {
    @Override
    public boolean replaySafeBeforeModelAdmission() {
        return true;
    }

    private final ModelSettings settings;
    private final ObjectMapper mapper;
    private final ChatHttpTransport transport;
    private final ChatProtocol protocol;
    private final WebClient mediaHttp;
    private final ModelObservations observations;
    private final ModelCapacity capacity;

    public CompatibleModels(ModelSettings settings, ObjectMapper mapper) {
        this(settings, mapper, null);
    }

    public CompatibleModels(
            ModelSettings settings, ObjectMapper mapper, ModelObservations observations) {
        this(settings, mapper, observations, null);
    }

    public CompatibleModels(
            ModelSettings settings,
            ObjectMapper mapper,
            ModelObservations observations,
            ModelCapacity capacity) {
        this.observations = observations;
        this.capacity = capacity;
        this.settings = settings;
        this.mapper = mapper;
        settings.validateStreaming();
        if (settings.getChatModel().isBlank())
            throw new IllegalArgumentException("AGENT_MODELS_CHAT_MODEL is required");
        var builder =
                WebClient.builder()
                        .clientConnector(
                                new ReactorClientHttpConnector(
                                        HttpClient.create().proxyWithSystemProperties()))
                        .baseUrl(settings.getBaseUrl().replaceAll("/+$", ""))
                        .codecs(c -> c.defaultCodecs().maxInMemorySize(1024 * 1024));
        if (!settings.getApiKey().isBlank())
            builder.defaultHeaders(h -> h.setBearerAuth(settings.getApiKey()));
        mediaHttp = builder.build();
        if (!settings.getProtocol().equals("openai-chat")
                && (!settings.getAsrModel().isBlank() || settings.isTtsEnabled()))
            throw new IllegalArgumentException(
                    "ASR/TTS requires a default openai-chat route; use a named route for native"
                            + " chat protocols");
        transport = new ChatHttpTransport(settings);
        protocol =
                settings.getProtocol().equals("openai-chat")
                                && settings.getProviderProfile().equals("none")
                        ? new OpenAiChatProtocol(settings)
                        : new ConnectChatProtocol(settings);
    }

    private record Request(Map<String, Object> body, ModelBudget.Ticket ticket) {}

    private Request request(List<Message> messages, List<ToolSpec> tools, boolean finalAnswer) {
        if (capacity != null && ModelBudget.currentRun() == null) {
            // Disabled workers still verify the shared switch before any unscoped request.
            capacity.checkConfiguration();
            if (capacity.enforced())
                throw new IllegalStateException("model_capacity_requires_run_scope");
        }
        var body = ChatRequestBudget.body(settings, messages, tools);
        if (finalAnswer && !tools.isEmpty()) body.put("tool_choice", "none");
        ResultRequestFormat.apply(body, settings, finalAnswer || tools.isEmpty());
        int estimated = ChatRequestBudget.estimate(mapper, body, messages.size(), tools.size());
        if (ModelBudget.enforcesTokenBudget() && estimated > ChatRequestBudget.maxInput(settings))
            throw new ModelBudget.Exceeded("model input token estimate exceeds budget");
        return new Request(
                body,
                ModelBudget.route(
                        ModelBudget.reserve(
                                estimated,
                                ChatRequestBudget.maxOutput(settings),
                                "chat",
                                settings.getRouteId(),
                                settings.getCapacityBucket(),
                                settings.getChatModel()),
                        settings));
    }

    @Override
    public boolean inputFits(List<Message> messages, List<ToolSpec> tools) {
        var body = ChatRequestBudget.body(settings, messages, tools);
        return !ModelBudget.enforcesTokenBudget()
                || ChatRequestBudget.estimate(mapper, body, messages.size(), tools.size())
                        <= ChatRequestBudget.maxInput(settings);
    }

    public String mode() {
        return "compatible";
    }

    public Flux<String> chat(List<Message> messages) {
        return chat(messages, List.of()).map(ChatChunk::content);
    }

    @Override
    public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
        return chat(messages, tools, false);
    }

    @Override
    public Flux<ChatChunk> finalAnswer(List<Message> messages, List<ToolSpec> tools) {
        return chat(messages, tools, true);
    }

    private Flux<ChatChunk> chat(
            List<Message> messages, List<ToolSpec> tools, boolean finalAnswer) {
        // Reserve on the owning worker, before reactive I/O leaves its budget/security scope.
        var request = request(messages, tools, finalAnswer);
        var captured = observations == null ? null : observations.capture();
        var selection = org.streamagent.domain.model.ExecutionSelection.current();
        int idle =
                selection == null || selection.profile() == null
                        ? settings.getChatIdleSeconds()
                        : selection.profile().idleSeconds();
        int first =
                selection == null || selection.profile() == null
                        ? settings.getChatFirstSeconds()
                        : selection.profile().firstResponseSeconds();
        return Flux.deferContextual(
                context -> {
                    var remaining = request.ticket().start();
                    var generation =
                            observations == null
                                    ? null
                                    : observations.start(
                                            context.getOrDefault(
                                                    ModelObservations.Context.class, captured),
                                            "chat",
                                            settings.getChatModel(),
                                            settings.getProvider(),
                                            messages,
                                            (request.body().containsKey("max_completion_tokens")
                                                    ? Map.of(
                                                            "max_completion_tokens",
                                                            request.body()
                                                                    .get("max_completion_tokens"))
                                                    : Map.of("token_budget_mode", "OBSERVE_ONLY")));
                    Flux<ChatChunk> stream =
                            Flux.defer(
                                    () -> {
                                        var prepared = protocol.prepare(request.body(), mapper);
                                        var turn =
                                                new ChatStreamValidator(
                                                        !finalAnswer && !tools.isEmpty(),
                                                        settings.getMaxToolProposals());
                                        return transport.stream(prepared, first, idle, generation)
                                                .concatMapIterable(
                                                        frame -> {
                                                            try {
                                                                return prepared.decoder()
                                                                        .accept(frame);
                                                            } finally {
                                                                // Capture usage before delivering
                                                                // any text (which may synchronously
                                                                // cancel),
                                                                // and also when a provider terminal
                                                                // carries usage but fails turn
                                                                // validation.
                                                                var usage =
                                                                        prepared.decoder().usage();
                                                                request.ticket().usage(usage);
                                                                if (generation != null)
                                                                    generation.usage(usage);
                                                            }
                                                        },
                                                        1)
                                                // Not run on cancellation/error: decoder.finish
                                                // validates the real
                                                // upstream completion before it may synthesize
                                                // terminal events.
                                                .concatWith(
                                                        Flux.defer(
                                                                () ->
                                                                        Flux.fromIterable(
                                                                                prepared.decoder()
                                                                                        .finish())))
                                                .<ChatChunk>handle(
                                                        (node, sink) -> {
                                                            request.ticket()
                                                                    .usage(node.path("usage"));
                                                            if (generation != null)
                                                                generation.usage(
                                                                        node.path("usage"));
                                                            if (node.hasNonNull("error"))
                                                                throw org.streamagent.domain.model
                                                                        .ModelFailure.upstream(
                                                                        node.path("error"));
                                                            var choices = node.path("choices");
                                                            if (!choices.isMissingNode()
                                                                    && (!choices.isArray()
                                                                            || choices.size() > 1))
                                                                throw new IllegalStateException(
                                                                        "invalid model choices");
                                                            String text =
                                                                    turn.accept(choices.path(0));
                                                            if (generation != null) {
                                                                generation.chunk(text);
                                                                if (choices.path(0)
                                                                                .path("delta")
                                                                                .path("tool_calls")
                                                                                .isArray()
                                                                        && !choices.path(0)
                                                                                .path("delta")
                                                                                .path("tool_calls")
                                                                                .isEmpty())
                                                                    generation.first();
                                                            }
                                                            if (!text.isEmpty())
                                                                sink.next(
                                                                        new ChatChunk(
                                                                                text, List.of()));
                                                        })
                                                .concatWith(
                                                        Flux.defer(
                                                                () -> {
                                                                    turn.done =
                                                                            prepared.decoder()
                                                                                    .completed();
                                                                    var calls = turn.finish();
                                                                    request.ticket()
                                                                            .routeCompleted();
                                                                    if (generation != null)
                                                                        generation.completed();
                                                                    if (generation != null
                                                                            && !calls.isEmpty())
                                                                        generation.first();
                                                                    return calls.isEmpty()
                                                                            ? Flux.empty()
                                                                            : Flux.just(
                                                                                    new ChatChunk(
                                                                                            "",
                                                                                            calls));
                                                                }));
                                    });
                    // Each timeout uses the same absolute permit deadline, even while deltas
                    // continue.
                    // timeout cancels the real source before switching to the typed deadline error.
                    if (remaining != null)
                        stream =
                                stream.timeout(
                                        Mono.defer(() -> Mono.delay(request.ticket().remaining())),
                                        ignored ->
                                                Mono.defer(
                                                        () ->
                                                                Mono.delay(
                                                                        request.ticket()
                                                                                .remaining())),
                                        Flux.error(
                                                new ModelCapacity.Limited(
                                                        "model_capacity_call_expired")));
                    return stream.doOnNext(chunk -> request.ticket().routeText(chunk.content()))
                            .doOnComplete(
                                    () -> {
                                        request.ticket().routeCompleted();
                                        if (generation != null) generation.completed();
                                    })
                            .doOnError(
                                    error -> {
                                        request.ticket().routeFailed();
                                        if (generation != null) generation.error(error);
                                    })
                            .doFinally(
                                    signal -> {
                                        if (generation != null) generation.end(signal);
                                    })
                            .doFinally(
                                    signal -> {
                                        request.ticket().routeEnded();
                                        request.ticket().terminated();
                                    })
                            .doOnSubscribe(request.ticket()::attached);
                });
    }

    public Mono<String> transcribe(byte[] pcm) {
        if (settings.getAsrModel().isBlank())
            return Mono.error(new IllegalStateException("ASR model is not configured"));
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("model", settings.getAsrModel());
        body.part("response_format", "json");
        body.part(
                        "file",
                        new ByteArrayResource(wav(pcm)) {
                            @Override
                            public String getFilename() {
                                return "utterance.wav";
                            }
                        })
                .contentType(MediaType.parseMediaType("audio/wav"));
        var captured = observations == null ? null : observations.capture();
        return Mono.deferContextual(
                context -> {
                    var generation =
                            observations == null
                                    ? null
                                    : observations.start(
                                            context.getOrDefault(
                                                    ModelObservations.Context.class, captured),
                                            "transcription",
                                            settings.getAsrModel(),
                                            settings.getProvider(),
                                            null,
                                            Map.of("audio_bytes", pcm.length));
                    return mediaHttp
                            .post()
                            .uri("/audio/transcriptions")
                            .body(BodyInserters.fromMultipartData(body.build()))
                            .retrieve()
                            .onStatus(
                                    HttpStatusCode::isError,
                                    r ->
                                            r.releaseBody()
                                                    .thenReturn(
                                                            new IllegalStateException(
                                                                    "ASR upstream HTTP "
                                                                            + r.statusCode()
                                                                                    .value())))
                            .bodyToMono(JsonNode.class)
                            .timeout(Duration.ofSeconds(settings.getSpeechTotalSeconds()))
                            .switchIfEmpty(
                                    Mono.error(new IllegalStateException("empty ASR response")))
                            .map(
                                    n -> {
                                        String text = n.path("text").asText("").strip();
                                        if (text.isEmpty() || text.length() > 4000)
                                            throw new IllegalStateException(
                                                    "ASR text empty or too long");
                                        if (generation != null) {
                                            generation.chunk(text);
                                            generation.completed();
                                        }
                                        return text;
                                    })
                            .doOnError(
                                    error -> {
                                        if (generation != null) generation.error(error);
                                    })
                            .doFinally(
                                    signal -> {
                                        if (generation != null) generation.end(signal);
                                    });
                });
    }

    public Flux<byte[]> synthesize(String text) {
        if (!settings.isTtsEnabled()) return Flux.empty();
        if (settings.getTtsModel().isBlank())
            return Flux.error(new IllegalStateException("TTS model is not configured"));
        var captured = observations == null ? null : observations.capture();
        return Flux.deferContextual(
                context -> {
                    var generation =
                            observations == null
                                    ? null
                                    : observations.start(
                                            context.getOrDefault(
                                                    ModelObservations.Context.class, captured),
                                            "speech",
                                            settings.getTtsModel(),
                                            settings.getProvider(),
                                            text,
                                            Map.of("voice", settings.getVoice()));
                    var request =
                            new java.util.LinkedHashMap<String, Object>(
                                    Map.of(
                                            "model",
                                            settings.getTtsModel(),
                                            "voice",
                                            settings.getVoice(),
                                            "input",
                                            text,
                                            "response_format",
                                            "pcm"));
                    if (settings.isSpeechSpeedConfigured())
                        request.put("speed", settings.getSpeechSpeed());
                    return mediaHttp
                            .post()
                            .uri("/audio/speech")
                            .contentType(MediaType.APPLICATION_JSON)
                            .bodyValue(request)
                            .retrieve()
                            .onStatus(
                                    HttpStatusCode::isError,
                                    r ->
                                            r.releaseBody()
                                                    .thenReturn(
                                                            new IllegalStateException(
                                                                    "TTS upstream HTTP "
                                                                            + r.statusCode()
                                                                                    .value())))
                            .onStatus(
                                    status ->
                                            settings.isSpeechSpeedConfigured()
                                                    && status.is2xxSuccessful(),
                                    response -> {
                                        String type =
                                                response.headers()
                                                        .contentType()
                                                        .map(
                                                                media ->
                                                                        media.getType()
                                                                                + "/"
                                                                                + media
                                                                                        .getSubtype())
                                                        .orElse("")
                                                        .toLowerCase(java.util.Locale.ROOT);
                                        return java.util.Set.of(
                                                                "application/octet-stream",
                                                                "audio/pcm",
                                                                "audio/l16",
                                                                "audio/raw")
                                                        .contains(type)
                                                ? Mono.empty()
                                                : response.releaseBody()
                                                        .thenReturn(
                                                                new IllegalStateException(
                                                                        "TTS response is not the"
                                                                                + " published PCM"
                                                                                + " format"));
                                    })
                            .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class)
                            // PCM playback/persistence may stop demand; only waiting for requested
                            // bytes is upstream idle.
                            .transform(
                                    body ->
                                            DemandAwareTimeout.apply(
                                                    body,
                                                    Duration.ofSeconds(
                                                            settings.getSpeechFirstSeconds()),
                                                    Duration.ofSeconds(
                                                            settings.getSpeechIdleSeconds())))
                            .map(
                                    buffer -> {
                                        try {
                                            byte[] bytes = new byte[buffer.readableByteCount()];
                                            buffer.read(bytes);
                                            if (generation != null && bytes.length > 0)
                                                generation.first();
                                            return bytes;
                                        } finally {
                                            org.springframework.core.io.buffer.DataBufferUtils
                                                    .release(buffer);
                                        }
                                    })
                            .doOnDiscard(
                                    org.springframework.core.io.buffer.DataBuffer.class,
                                    org.springframework.core.io.buffer.DataBufferUtils::release)
                            .doOnComplete(
                                    () -> {
                                        if (generation != null) generation.completed();
                                    })
                            .doOnError(
                                    error -> {
                                        if (generation != null) generation.error(error);
                                    })
                            .doFinally(
                                    signal -> {
                                        if (generation != null) generation.end(signal);
                                    });
                });
    }

    public static byte[] wav(byte[] pcm) {
        ByteBuffer b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(36 + pcm.length)
                .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(16)
                .putShort((short) 1)
                .putShort((short) 1)
                .putInt(16000)
                .putInt(32000)
                .putShort((short) 2)
                .putShort((short) 16)
                .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII))
                .putInt(pcm.length)
                .put(pcm);
        return b.array();
    }
}
