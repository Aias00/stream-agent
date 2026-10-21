package org.streamagent.model;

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
    public CompatibleModels(ModelSettings settings, ObjectMapper mapper) {
        this.settings = settings; this.mapper = mapper;
        if (settings.getChatModel().isBlank()) throw new IllegalArgumentException("AGENT_MODELS_CHAT_MODEL is required");
        var builder = WebClient.builder().baseUrl(settings.getBaseUrl().replaceAll("/+$", ""))
            .codecs(c -> c.defaultCodecs().maxInMemorySize(1024 * 1024));
        if (!settings.getApiKey().isBlank()) builder.defaultHeaders(h -> h.setBearerAuth(settings.getApiKey()));
        http = builder.build();
    }
    private record Request(Map<String,Object> body,ModelBudget.Ticket ticket){}
    private Request request(List<Message> messages,List<ToolSpec> tools,boolean stream) {
        var policy=org.streamagent.admin.AgentConfiguration.current();
        int maxInput=policy==null?settings.getMaxInputTokens():policy.maxInputTokens();
        int maxOutput=policy==null?settings.getMaxOutputTokens():policy.maxOutputTokens();
        var body=new LinkedHashMap<String,Object>();body.put("model",settings.getChatModel());body.put("stream",stream);body.put("messages",messages);
        body.put("max_completion_tokens",maxOutput);
        if(stream)body.put("stream_options",Map.of("include_usage",true));
        else {body.put("tools",tools);body.put("tool_choice","auto");body.put("parallel_tool_calls",false);}
        // UTF-8 bytes plus explicit framing allowance: conservative estimate, not provider billing tokens.
        int estimated;
        try {estimated=Math.addExact(mapper.writeValueAsBytes(body).length,Math.multiplyExact(messages.size()+tools.size(),32));}
        catch(Exception e){throw new IllegalArgumentException("model input cannot be estimated",e);}
        if(estimated>maxInput)throw new ModelBudget.Exceeded("model input token estimate exceeds budget");
        return new Request(body,ModelBudget.reserve(estimated,maxOutput,stream?"chat":"plan"));
    }
    public String mode() { return "compatible"; }
    public Flux<String> chat(List<Message> messages) {
        var request=request(messages,List.of(),true);
        return Flux.defer(() -> {
            boolean[] done = {false};
            return http.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request.body())
                .retrieve().onStatus(HttpStatusCode::isError, r -> r.releaseBody().thenReturn(new IllegalStateException("chat upstream HTTP " + r.statusCode().value())))
                .bodyToFlux(new ParameterizedTypeReference<ServerSentEvent<String>>() {})
                .timeout(Duration.ofSeconds(15)).takeUntil(e -> "[DONE]".equals(e.data()))
                .handle((event, sink) -> {
                    String data = event.data();
                    if (data == null || data.isBlank()) return;
                    if (data.equals("[DONE]")) { done[0] = true; return; }
                    try {
                        JsonNode node = mapper.readTree(data);
                        request.ticket().usage(node.path("usage"));
                        if (node.has("error")) throw new IllegalStateException("chat upstream returned an error");
                        JsonNode choice = node.path("choices").path(0);
                        String reason = choice.path("finish_reason").asText("");
                        if (!reason.isBlank() && !reason.equals("null")) {
                            if (!reason.equals("stop")) throw new IllegalStateException("chat incomplete: " + reason);
                            done[0] = true;
                        }
                        String text = choice.path("delta").path("content").asText("");
                        if (!text.isEmpty()) sink.next(text);
                    } catch (Exception ex) { sink.error(new IllegalStateException("invalid or incomplete chat stream", ex)); }
                }).cast(String.class)
                .concatWith(Flux.defer(() -> done[0] ? Flux.empty() : Flux.error(new IllegalStateException("chat stream ended without completion"))));
        });
    }
    @Override public Mono<Plan> plan(List<Message> messages,List<ToolSpec> tools) {
        var request=request(messages,tools,false);
        return http.post().uri("/chat/completions").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(request.body())
            .retrieve().onStatus(HttpStatusCode::isError,r->r.releaseBody().thenReturn(new IllegalStateException("tool planning upstream HTTP "+r.statusCode().value())))
            // AgentTools owns the remaining planning/tool budget and cancels this request on expiry.
            .bodyToMono(JsonNode.class)
            .switchIfEmpty(Mono.error(new IllegalStateException("empty tool plan")))
            .map(node->{
                request.ticket().usage(node.path("usage"));
                var choice=node.path("choices").path(0);String reason=choice.path("finish_reason").asText();var message=choice.path("message");
                if(node.has("error") || !Set.of("stop","tool_calls").contains(reason))throw new IllegalStateException("incomplete tool plan");
                var calls=new ArrayList<ToolCall>();var values=message.path("tool_calls");
                if(!values.isMissingNode() && !values.isArray())throw new IllegalStateException("invalid tool calls");
                if(values.size()>4)throw new IllegalStateException("too many tool calls per turn");
                for(var call:values) {
                    String id=call.path("id").asText(),type=call.path("type").asText(),name=call.path("function").path("name").asText(),arguments=call.path("function").path("arguments").asText();
                    if(!id.matches("[A-Za-z0-9_-]{1,128}") || !type.equals("function") || !name.matches("[A-Za-z0-9_-]{1,64}") || arguments.length()>16384)throw new IllegalStateException("invalid tool call metadata");
                    calls.add(new ToolCall(id,type,new FunctionCall(name,arguments)));
                }
                if(reason.equals("tool_calls")!=!calls.isEmpty())throw new IllegalStateException("incomplete tool-call turn");
                String content=message.path("content").asText("");if(content.length()>16000)throw new IllegalStateException("oversized tool plan");
                return new Plan(content,List.copyOf(calls));
            });
    }
    public Mono<String> transcribe(byte[] pcm) {
        if (settings.getAsrModel().isBlank()) return Mono.error(new IllegalStateException("ASR model is not configured"));
        MultipartBodyBuilder body = new MultipartBodyBuilder();
        body.part("model", settings.getAsrModel()); body.part("response_format", "json");
        body.part("file", new ByteArrayResource(wav(pcm)) { @Override public String getFilename() { return "utterance.wav"; } }).contentType(MediaType.parseMediaType("audio/wav"));
        return http.post().uri("/audio/transcriptions").body(BodyInserters.fromMultipartData(body.build()))
            .retrieve().onStatus(HttpStatusCode::isError, r -> r.releaseBody().thenReturn(new IllegalStateException("ASR upstream HTTP " + r.statusCode().value())))
            .bodyToMono(JsonNode.class).timeout(Duration.ofSeconds(20))
            .switchIfEmpty(Mono.error(new IllegalStateException("empty ASR response")))
            .map(n -> { String text = n.path("text").asText("").strip(); if (text.isEmpty() || text.length() > 4000) throw new IllegalStateException("ASR text empty or too long"); return text; });
    }
    public Flux<byte[]> synthesize(String text) {
        if (!settings.isTtsEnabled()) return Flux.empty();
        if (settings.getTtsModel().isBlank()) return Flux.error(new IllegalStateException("TTS model is not configured"));
        return http.post().uri("/audio/speech").contentType(MediaType.APPLICATION_JSON)
            .bodyValue(Map.of("model", settings.getTtsModel(), "voice", settings.getVoice(), "input", text, "response_format", "pcm"))
            .retrieve().onStatus(HttpStatusCode::isError, r -> r.releaseBody().thenReturn(new IllegalStateException("TTS upstream HTTP " + r.statusCode().value())))
            .bodyToFlux(org.springframework.core.io.buffer.DataBuffer.class).timeout(Duration.ofSeconds(15))
            .map(buffer -> {
                try { byte[] bytes = new byte[buffer.readableByteCount()]; buffer.read(bytes); return bytes; }
                finally { org.springframework.core.io.buffer.DataBufferUtils.release(buffer); }
            }).doOnDiscard(org.springframework.core.io.buffer.DataBuffer.class, org.springframework.core.io.buffer.DataBufferUtils::release);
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
