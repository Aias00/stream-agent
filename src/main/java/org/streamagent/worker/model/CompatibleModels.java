package org.streamagent.worker.model;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.model.ModelSettings;

import com.fasterxml.jackson.databind.*;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.*;
import java.nio.*;
import java.time.Duration;
import java.util.*;

/** Configurable Chat Completions / transcription / speech compatibility contract. */
public final class CompatibleModels implements Models {
    private final ModelSettings settings;
    private final ObjectMapper mapper;
    private final WebClient http;
    private final ModelObservations observations;
    public CompatibleModels(ModelSettings settings, ObjectMapper mapper) {
        this(settings,mapper,null);
    }
    public CompatibleModels(ModelSettings settings,ObjectMapper mapper,ModelObservations observations) {
        this.observations=observations;
        this.settings = settings; this.mapper = mapper;
        if (settings.getChatModel().isBlank()) throw new IllegalArgumentException("AGENT_MODELS_CHAT_MODEL is required");
        var builder = WebClient.builder().baseUrl(settings.getBaseUrl().replaceAll("/+$", ""))
            .codecs(c -> c.defaultCodecs().maxInMemorySize(1024 * 1024));
        if (!settings.getApiKey().isBlank()) builder.defaultHeaders(h -> h.setBearerAuth(settings.getApiKey()));
        http = builder.build();
    }
    private record Request(Map<String,Object> body,ModelBudget.Ticket ticket){}
    private Request request(List<Message> messages,List<ToolSpec> tools) {
        var policy=org.streamagent.domain.admin.AgentConfiguration.current();
        int maxInput=policy==null?settings.getMaxInputTokens():Math.min(settings.getMaxInputTokens(),policy.maxInputTokens());
        int maxOutput=policy==null?settings.getMaxOutputTokens():Math.min(settings.getMaxOutputTokens(),policy.maxOutputTokens());
        var body=new LinkedHashMap<String,Object>();body.put("model",settings.getChatModel());body.put("stream",true);body.put("messages",messages);
        body.put("max_completion_tokens",maxOutput);
        body.put("stream_options",Map.of("include_usage",true));
        if(!tools.isEmpty()){body.put("tools",tools);body.put("tool_choice","auto");body.put("parallel_tool_calls",false);}
        // UTF-8 bytes plus explicit framing allowance: conservative estimate, not provider billing tokens.
        int estimated;
        try {estimated=Math.addExact(mapper.writeValueAsBytes(body).length,Math.multiplyExact(messages.size()+tools.size(),32));}
        catch(Exception e){throw new IllegalArgumentException("model input cannot be estimated",e);}
        if(estimated>maxInput)throw new ModelBudget.Exceeded("model input token estimate exceeds budget");
        return new Request(body,ModelBudget.reserve(estimated,maxOutput,"chat"));
    }
    public String mode() { return "compatible"; }
    public Flux<String> chat(List<Message> messages) {
        return chat(messages,List.of()).map(ChatChunk::content);
    }
    @Override public Flux<ChatChunk> chat(List<Message> messages,List<ToolSpec> tools) {
        // Reserve on the owning worker, before reactive I/O leaves its budget/security scope.
        var request=request(messages,tools);
        var captured=observations==null?null:observations.capture();
        return Flux.deferContextual(context -> {
            var generation=observations==null?null:observations.start(context.getOrDefault(ModelObservations.Context.class,captured),"chat",settings.getChatModel(),settings.getProvider(),messages,Map.of("max_completion_tokens",request.body().get("max_completion_tokens")));
            var turn=new StreamingTurn(!tools.isEmpty());
            return http.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request.body())
                .retrieve().onStatus(HttpStatusCode::isError, r -> r.releaseBody().thenReturn(new IllegalStateException("chat upstream HTTP " + r.statusCode().value())))
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .timeout(Mono.delay(Duration.ofSeconds(tools.isEmpty()?15:60)),event->Mono.delay(Duration.ofSeconds(15)))
                .takeUntil(e -> "[DONE]".equals(e.data()))
                .<ChatChunk>handle((event, sink) -> {
                    String data = event.data();
                    if (data == null || data.isBlank()) return;
                    if (data.equals("[DONE]")) { turn.done = true; return; }
                    try {
                        JsonNode node = mapper.readTree(data);
                        request.ticket().usage(node.path("usage"));
                        if(generation!=null)generation.usage(node.path("usage"));
                        if (node.has("error")) throw new IllegalStateException("chat upstream returned an error");
                        String text=turn.accept(node.path("choices").path(0));
                        if(generation!=null)generation.chunk(text);
                        if(generation!=null && node.path("choices").path(0).path("delta").path("tool_calls").isArray()
                            && !node.path("choices").path(0).path("delta").path("tool_calls").isEmpty())generation.first();
                        if (!text.isEmpty()) sink.next(new ChatChunk(text,List.of()));
                    } catch (Exception ex) { sink.error(new IllegalStateException("invalid or incomplete chat stream", ex)); }
                }).concatWith(Flux.defer(()->{
                    var calls=turn.finish();
                    if(generation!=null && !calls.isEmpty())generation.first();
                    return calls.isEmpty()?Flux.empty():Flux.just(new ChatChunk("",calls));
                })).doOnError(error->{if(generation!=null)generation.error(error);})
                .doFinally(signal->{if(generation!=null)generation.end(signal);});
        });
    }
    private static final class StreamingTurn {
        final boolean toolsAllowed;
        final SortedMap<Integer,CallParts> calls=new TreeMap<>();
        boolean done;
        String finishReason="";
        int textLength;
        StreamingTurn(boolean toolsAllowed){this.toolsAllowed=toolsAllowed;}
        String accept(JsonNode choice) {
            if(choice.isMissingNode())return ""; // Usage-only SSE chunk.
            if(choice.path("index").asInt(0)!=0)throw new IllegalStateException("unexpected choice");
            var delta=choice.path("delta");String text=delta.path("content").asText("");
            var fragments=delta.path("tool_calls");
            if(!finishReason.isEmpty() && (!text.isEmpty() || !fragments.isMissingNode() && !fragments.isNull()))throw new IllegalStateException("delta after turn completion");
            textLength+=text.length();if(textLength>16000)throw new IllegalStateException("oversized model turn");
            if(!fragments.isMissingNode() && !fragments.isNull()) {
                if(!toolsAllowed || !fragments.isArray() || fragments.size()>4)throw new IllegalStateException("invalid tool calls");
                for(var fragment:fragments) {
                    var index=fragment.path("index");
                    if(!index.isIntegralNumber() || !index.canConvertToInt() || index.asInt()<0 || index.asInt()>3)throw new IllegalStateException("invalid tool call index");
                    var call=calls.computeIfAbsent(index.asInt(),ignored->new CallParts());
                    call.append(fragment);
                }
            }
            String reason=choice.path("finish_reason").asText("");
            if(!reason.isEmpty()) {
                if(!finishReason.isEmpty() || !Set.of("stop","tool_calls").contains(reason))throw new IllegalStateException("incomplete model turn");
                finishReason=reason;
            }
            return text;
        }
        List<ToolCall> finish() {
            if(!done && finishReason.isEmpty())throw new IllegalStateException("chat stream ended without completion");
            if(finishReason.equals("tool_calls")!=!calls.isEmpty())throw new IllegalStateException("incomplete tool-call turn");
            var result=new ArrayList<ToolCall>();var ids=new HashSet<String>();
            for(var entry:calls.entrySet()) {
                if(entry.getKey()!=result.size())throw new IllegalStateException("tool call index gap");
                var call=entry.getValue().build();
                if(!ids.add(call.id()))throw new IllegalStateException("duplicate tool-call id");
                result.add(call);
            }
            return List.copyOf(result);
        }
    }
    private static final class CallParts {
        final StringBuilder id=new StringBuilder(),type=new StringBuilder(),name=new StringBuilder(),arguments=new StringBuilder();
        void append(JsonNode delta) {
            append(id,delta.path("id"),128);append(type,delta.path("type"),16);
            append(name,delta.path("function").path("name"),64);append(arguments,delta.path("function").path("arguments"),16384);
        }
        static void append(StringBuilder target,JsonNode part,int limit) {
            if(part.isMissingNode() || part.isNull())return;
            if(!part.isTextual() || target.length()+part.textValue().length()>limit)throw new IllegalStateException("invalid tool call fragment");
            target.append(part.textValue());
        }
        ToolCall build() {
            if(!id.toString().matches("[A-Za-z0-9_-]{1,128}") || !type.toString().equals("function") || !name.toString().matches("[A-Za-z0-9_-]{1,64}"))throw new IllegalStateException("invalid tool call metadata");
            return new ToolCall(id.toString(),type.toString(),new FunctionCall(name.toString(),arguments.toString()));
        }
    }
    public Mono<String> transcribe(byte[] pcm) {
        if (settings.getAsrModel().isBlank()) return Mono.error(new IllegalStateException("ASR model is not configured"));
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("model", settings.getAsrModel()); body.part("response_format", "json");
        body.part("file", new ByteArrayResource(wav(pcm)) { @Override public String getFilename() { return "utterance.wav"; } }).contentType(MediaType.parseMediaType("audio/wav"));
        var captured=observations==null?null:observations.capture();
        return Mono.deferContextual(context->{
            var generation=observations==null?null:observations.start(context.getOrDefault(ModelObservations.Context.class,captured),"transcription",settings.getAsrModel(),settings.getProvider(),null,Map.of("audio_bytes",pcm.length));
            return http.post().uri("/audio/transcriptions").body(BodyInserters.fromMultipartData(body.build()))
            .retrieve().onStatus(HttpStatusCode::isError, r -> r.releaseBody().thenReturn(new IllegalStateException("ASR upstream HTTP " + r.statusCode().value())))
            .bodyToMono(JsonNode.class).timeout(Duration.ofSeconds(20))
            .switchIfEmpty(Mono.error(new IllegalStateException("empty ASR response")))
            .map(n -> { String text = n.path("text").asText("").strip(); if (text.isEmpty() || text.length() > 4000) throw new IllegalStateException("ASR text empty or too long");if(generation!=null)generation.chunk(text);return text; })
            .doOnError(error->{if(generation!=null)generation.error(error);}).doFinally(signal->{if(generation!=null)generation.end(signal);});
        });
    }
    public Flux<byte[]> synthesize(String text) {
        if (!settings.isTtsEnabled()) return Flux.empty();
        if (settings.getTtsModel().isBlank()) return Flux.error(new IllegalStateException("TTS model is not configured"));
        var captured=observations==null?null:observations.capture();
        return Flux.deferContextual(context->{
            var generation=observations==null?null:observations.start(context.getOrDefault(ModelObservations.Context.class,captured),"speech",settings.getTtsModel(),settings.getProvider(),text,Map.of("voice",settings.getVoice()));
            return http.post().uri("/audio/speech").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("model", settings.getTtsModel(), "voice", settings.getVoice(), "input", text, "response_format", "pcm"))
            .retrieve().onStatus(HttpStatusCode::isError, r -> r.releaseBody().thenReturn(new IllegalStateException("TTS upstream HTTP " + r.statusCode().value())))
            .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class).timeout(Duration.ofSeconds(15))
            .map(buffer -> {
                try { byte[] bytes = new byte[buffer.readableByteCount()]; buffer.read(bytes);if(generation!=null && bytes.length>0)generation.first();return bytes; }
                finally { org.springframework.core.io.buffer.DataBufferUtils.release(buffer); }
            }).doOnDiscard(org.springframework.core.io.buffer.DataBuffer.class, org.springframework.core.io.buffer.DataBufferUtils::release)
            .doOnError(error->{if(generation!=null)generation.error(error);}).doFinally(signal->{if(generation!=null)generation.end(signal);});
        });
    }
    public static byte[] wav(byte[] pcm) {
        ByteBuffer b = ByteBuffer.allocate(44 + pcm.length).order(ByteOrder.LITTLE_ENDIAN);
        b.put("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(36 + pcm.length)
            .put("WAVEfmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(16).putShort((short)1).putShort((short)1)
            .putInt(16000).putInt(32000).putShort((short)2).putShort((short)16)
            .put("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII)).putInt(pcm.length).put(pcm);
        return b.array();
    }
}
