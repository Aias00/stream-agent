package org.streamagent.worker.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import io.github.agenticai.connect.Connect;
import io.github.agenticai.connect.ConversionContext;
import io.github.agenticai.connect.ConversionResult;
import io.github.agenticai.connect.Diagnostic;
import io.github.agenticai.connect.Format;
import io.github.agenticai.connect.Options;
import io.github.agenticai.connect.ProviderProfile;
import io.github.agenticai.connect.Reasoning;
import io.github.agenticai.connect.ResponseStreamState;
import io.github.agenticai.connect.StreamOptions;

import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.util.UriUtils;
import org.streamagent.domain.model.ModelSettings;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * In-process protocol conversion. HTTP, cancellation, demand and reservation belong to the host.
 */
final class ConnectChatProtocol implements ChatProtocol {
    private static final Connect CONNECT =
            new Connect(); // No remote-media resolver or provider-hosted tools.
    private final ModelSettings settings;
    private final Format format;

    ConnectChatProtocol(ModelSettings settings) {
        this.settings = settings;
        format =
                switch (settings.getProtocol()) {
                    case "openai-chat" -> Format.OPENAI_CHAT;
                    case "openai-responses" -> Format.OPENAI_RESPONSES;
                    case "anthropic" -> Format.CLAUDE;
                    case "gemini" -> Format.GEMINI;
                    default -> throw new IllegalArgumentException("unsupported model protocol");
                };
        if (!Set.of("none", "deepseek-chat").contains(settings.getProviderProfile())
                || settings.getProviderProfile().equals("deepseek-chat")
                        && format != Format.OPENAI_CHAT)
            throw new IllegalArgumentException("unsupported model provider profile");
    }

    @Override
    public Prepared prepare(Map<String, Object> canonicalRequest, ObjectMapper mapper) {
        var options = new Options();
        options.toolLossPolicy = Options.LossPolicy.SAFE;
        var context = new ConversionContext(options);
        context.originModel = String.valueOf(canonicalRequest.getOrDefault("model", ""));
        context.upstreamModel = settings.getChatModel();
        if (settings.getProviderProfile().equals("deepseek-chat")) {
            options.providerProfile = ProviderProfile.deepSeekChat();
            // Models.Message cannot replay provider-private reasoning history between tool turns.
            context.reasoning = new Reasoning.Intent("disabled", "none", null, false);
        }
        try {
            var request =
                    com.google.gson.JsonParser.parseString(
                                    mapper.writeValueAsString(canonicalRequest))
                            .getAsJsonObject();
            var result = CONNECT.convertRequest(Format.OPENAI_CHAT, format, request, context);
            if (result.diagnostics().stream()
                    .anyMatch(d -> d.severity() == Diagnostic.Severity.ERROR))
                throw new IllegalArgumentException("unsupported model protocol request");
            var headers = new LinkedHashMap<String, String>();
            if (format == Format.CLAUDE) headers.put("anthropic-version", "2023-06-01");
            if (!settings.getApiKey().isBlank()) {
                switch (format) {
                    case CLAUDE -> headers.put("x-api-key", settings.getApiKey());
                    case GEMINI -> headers.put("x-goog-api-key", settings.getApiKey());
                    default -> headers.put("Authorization", "Bearer " + settings.getApiKey());
                }
            }
            String path =
                    switch (format) {
                        case OPENAI_CHAT -> "/chat/completions";
                        case OPENAI_RESPONSES -> "/responses";
                        case CLAUDE -> "/messages";
                        case GEMINI ->
                                "/models/"
                                        + UriUtils.encodePathSegment(
                                                settings.getChatModel(), StandardCharsets.UTF_8)
                                        + ":streamGenerateContent?alt=sse";
                    };
            var streamOptions = new StreamOptions();
            // Usage is emitted below only when native input AND output fields have really been
            // reported.
            streamOptions.includeUsage = false;
            var state =
                    CONNECT.newResponseStream(format, Format.OPENAI_CHAT, streamOptions, context);
            return new Prepared(
                    path,
                    Map.copyOf(headers),
                    mapper.readTree(result.json()),
                    new StreamDecoder(
                            format,
                            state,
                            mapper,
                            settings.getMaxStreamBytes(),
                            settings.getMaxStreamEvents()));
        } catch (Exception invalid) {
            // Provider diagnostics and parse exceptions may contain request contents; keep errors
            // bounded and private.
            throw new IllegalArgumentException("unsupported model protocol request");
        }
    }

    private static final class StreamDecoder implements Decoder {
        private final Format format;
        private final ResponseStreamState state;
        private final ObjectMapper json;
        private final long maxBytes;
        private final int maxEvents;
        private long bytes;
        private int events, toolCount, nextClaudeBlock;
        private boolean terminal, finished, failed, started;
        private ObjectNode usageParts;
        private JsonNode latestUsage =
                com.fasterxml.jackson.databind.node.MissingNode.getInstance();
        private String stopReason = "";
        private final Map<Integer, Item> items = new HashMap<>();
        private final Map<String, Item> itemIds = new HashMap<>();
        private final Set<String> callIds = new HashSet<>();
        private final Map<Integer, String> emittedIds = new HashMap<>();

        StreamDecoder(
                Format format,
                ResponseStreamState state,
                ObjectMapper mapper,
                long maxBytes,
                int maxEvents) {
            this.format = format;
            this.state = state;
            this.maxBytes = maxBytes;
            this.maxEvents = maxEvents;
            json =
                    mapper.copy()
                            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            usageParts = json.createObjectNode();
        }

        @Override
        public List<JsonNode> accept(ServerSentEvent<String> frame) {
            if (failed || finished || terminal) throw invalid("event after source completion");
            try {
                // A second bound immediately before the stateful converter; transport also counts
                // raw wire bytes.
                String data = frame.data();
                long size = data == null ? 0 : data.getBytes(StandardCharsets.UTF_8).length;
                if (++events > maxEvents || size > maxBytes - bytes)
                    throw invalid("model stream budget exceeded");
                bytes += size;
                if (data == null || data.isBlank()) return List.of();
                if (data.equals("[DONE]")) {
                    if (format != Format.OPENAI_CHAT || stopReason.isEmpty())
                        throw invalid("source completion missing");
                    terminal = true;
                    return List.of();
                }
                JsonNode node = parse(data);
                // Failed/incomplete native terminals can still contain billable usage. Validate it
                // independently before semantic checks; it must never authorize output or tools.
                boolean hasUsage = captureUsage(nativeUsage(node));
                String eventType = frame.event();
                if ((format == Format.CLAUDE || format == Format.OPENAI_RESPONSES)
                        && eventType != null
                        && !eventType.equals("message")
                        && !eventType.equals(text(node, "type")))
                    throw invalid("mismatched SSE event type");
                if (node.hasNonNull("error"))
                    throw org.streamagent.domain.model.ModelFailure.upstream(node.path("error"));
                var extra = new ArrayList<JsonNode>();
                switch (format) {
                    case OPENAI_CHAT -> chat(node);
                    case CLAUDE -> claude(node, extra);
                    case OPENAI_RESPONSES -> responses(node);
                    case GEMINI -> gemini(node);
                }
                var converted =
                        state.accept(
                                com.google.gson.JsonParser.parseString(node.toString())
                                        .getAsJsonObject());
                rejectDiagnostics();
                var result = converted(converted);
                result.addAll(extra);
                if (hasUsage && !latestUsage.isMissingNode()) result.add(usageEvent());
                return List.copyOf(result);
            } catch (RuntimeException invalid) {
                failed = true;
                if (invalid instanceof IllegalStateException) throw invalid;
                throw invalid("invalid model protocol event");
            }
        }

        @Override
        public JsonNode usage() {
            return latestUsage;
        }

        @Override
        public List<JsonNode> finish() {
            if (failed) throw invalid("failed model stream");
            if (finished) return List.of();
            // A converter flush is not evidence of an upstream terminal event: Connect otherwise
            // invents stop.
            if (!terminal && !(format == Format.OPENAI_CHAT && !stopReason.isEmpty()))
                throw invalid("model stream ended without source completion");
            var result = converted(state.finish());
            rejectDiagnostics();
            finished = true;
            return List.copyOf(result);
        }

        @Override
        public boolean terminalFrame(ServerSentEvent<String> frame) {
            String data = frame.data();
            if (data == null || data.isBlank()) return false;
            if (format == Format.OPENAI_CHAT) return data.equals("[DONE]");
            try {
                JsonNode node = parse(data);
                return switch (format) {
                    case CLAUDE -> Set.of("message_stop", "error").contains(text(node, "type"));
                    case OPENAI_RESPONSES ->
                            Set.of(
                                            "response.completed",
                                            "response.failed",
                                            "response.incomplete",
                                            "error")
                                    .contains(text(node, "type"));
                    case GEMINI ->
                            present(node.path("error"))
                                    || present(
                                            node.path("candidates").path(0).path("finishReason"));
                    default -> false;
                };
            } catch (RuntimeException invalid) {
                return false;
            } // accept() owns validation and state changes.
        }

        private void chat(JsonNode node) {
            JsonNode choices = node.path("choices");
            if (!choices.isArray() || choices.size() > 1) throw invalid("invalid chat choices");
            if (choices.isEmpty()) return;
            JsonNode choice = choices.get(0), delta = choice.path("delta");
            if (index(choice, "index", 0, 0) != 0 || !delta.isObject())
                throw invalid("invalid chat choice");
            rejectFields(
                    delta, "reasoning", "reasoning_content", "refusal", "audio", "function_call");
            if (present(delta.path("content")) && !delta.path("content").isTextual())
                throw invalid("unsupported chat content");
            JsonNode calls = delta.path("tool_calls");
            if (present(calls)) {
                if (!calls.isArray() || calls.size() > 16) throw invalid("invalid tool calls");
                for (JsonNode call : calls) index(call, "index", -1, 15);
            }
            String reason = text(choice, "finish_reason");
            if (reason.equals("length"))
                throw new org.streamagent.domain.model.ModelFailure(
                        org.streamagent.domain.model.ModelFailure.Kind.MODEL_OUTPUT_LIMIT);
            if (!reason.isEmpty()) {
                if (!stopReason.isEmpty() || !Set.of("stop", "tool_calls").contains(reason))
                    throw invalid("incomplete chat turn");
                stopReason = reason;
            }
        }

        private void claude(JsonNode node, List<JsonNode> extra) {
            String type = text(node, "type");
            if (!type.equals("ping") && !type.equals("message_start") && !started)
                throw invalid("missing message start");
            if (!stopReason.isEmpty()
                    && !Set.of("message_stop", "ping", "message_delta").contains(type))
                throw invalid("event after message delta");
            switch (type) {
                case "ping" -> {}
                case "message_start" -> {
                    if (started) throw invalid("duplicate message start");
                    JsonNode message = node.path("message");
                    if (!message.isObject() || present(message.path("content")))
                        throw invalid("unsupported initial message content");
                    started = true;
                }
                case "content_block_start" -> {
                    int index = index(node, "index", -1, 63);
                    if (index != nextClaudeBlock++) throw invalid("nonsequential content block");
                    JsonNode block = node.path("content_block");
                    String kind = text(block, "type");
                    Item item;
                    if (kind.equals("text")) {
                        rejectFields(block, "citations");
                        text(block, "text");
                        item = new Item(kind, "", "", -1);
                    } else if (kind.equals("tool_use")) {
                        item = tool(text(block, "id"), text(block, "name"));
                        JsonNode input = block.path("input");
                        if (!input.isObject()) throw invalid("invalid initial tool input");
                        if (!input.isEmpty()) item.append(input.toString());
                    } else throw invalid("unsupported content block");
                    items.put(index, item);
                }
                case "content_block_delta" -> {
                    Item item = item(node, "index");
                    if (item.ended) throw invalid("delta after content block stop");
                    JsonNode delta = node.path("delta");
                    String kind = text(delta, "type");
                    if (kind.equals("text_delta") && item.kind.equals("text")) text(delta, "text");
                    else if (kind.equals("input_json_delta") && item.kind.equals("function_call"))
                        item.append(text(delta, "partial_json"));
                    else throw invalid("unsupported content delta");
                }
                case "content_block_stop" -> {
                    Item item = item(node, "index");
                    if (item.ended) throw invalid("duplicate content block stop");
                    item.ended = true;
                    if (item.kind.equals("function_call") && item.arguments.isEmpty()) {
                        // Claude legitimately starts an empty input object and sends no parameter
                        // deltas.
                        item.append("{}");
                        extra.add(argumentsEvent(item.toolIndex, "{}"));
                    }
                }
                case "message_delta" -> {
                    String reason = text(node.path("delta"), "stop_reason");
                    // Usage can arrive in multiple deltas, before or after the delta carrying
                    // stop_reason.
                    if (reason.isEmpty()) break;
                    if (!stopReason.isEmpty()
                            || items.values().stream().anyMatch(item -> !item.ended))
                        throw invalid("unclosed or already stopped turn");
                    if (!Set.of("end_turn", "stop_sequence", "tool_use").contains(reason)
                            || reason.equals("tool_use") != (toolCount > 0))
                        throw invalid("incomplete Claude turn");
                    stopReason = reason;
                }
                case "message_stop" -> {
                    if (stopReason.isEmpty()
                            || items.values().stream().anyMatch(item -> !item.ended))
                        throw invalid("incomplete Claude turn");
                    terminal = true;
                }
                default -> throw invalid("unsupported Claude event");
            }
        }

        private void responses(JsonNode node) {
            String type = text(node, "type");
            switch (type) {
                case "response.created", "response.in_progress" ->
                        inspectResponse(node.path("response"));
                case "response.output_text.delta", "response.output_text.done" -> {
                    index(node, "output_index", 0, 63);
                    index(node, "content_index", 0, 63);
                    text(node, type.endsWith(".delta") ? "delta" : "text");
                }
                case "response.content_part.added", "response.content_part.done" -> {
                    index(node, "output_index", 0, 63);
                    index(node, "content_index", 0, 63);
                    inspectPart(node.path("part"));
                }
                case "response.output_item.added" -> {
                    int index = index(node, "output_index", -1, 63);
                    if (items.containsKey(index)) throw invalid("duplicate output item");
                    JsonNode source = node.path("item");
                    inspectResponseItem(source);
                    String id = text(source, "id");
                    if (id.isEmpty() || id.length() > 128 || itemIds.containsKey(id))
                        throw invalid("invalid output item id");
                    Item item =
                            text(source, "type").equals("function_call")
                                    ? tool(text(source, "call_id"), text(source, "name"))
                                    : new Item("message", "", "", -1);
                    if (item.kind.equals("function_call")) item.append(text(source, "arguments"));
                    items.put(index, item);
                    itemIds.put(id, item);
                }
                case "response.function_call_arguments.delta" -> {
                    Item item = responseTool(node);
                    if (item.ended) throw invalid("tool delta after done");
                    item.append(text(node, "delta"));
                }
                case "response.function_call_arguments.done" -> {
                    Item item = responseTool(node);
                    String complete = text(node, "arguments");
                    if (complete.isEmpty() || !item.arguments.toString().equals(complete))
                        throw invalid("mismatched completed arguments");
                    item.ended = true;
                }
                case "response.output_item.done" -> {
                    JsonNode source = node.path("item");
                    inspectCompletedItem(source);
                    if (text(source, "type").equals("function_call")) {
                        Item item = item(node, "output_index");
                        if (!item.kind.equals("function_call")
                                || !item.callId.equals(text(source, "call_id"))
                                || !item.name.equals(text(source, "name"))
                                || !item.arguments.toString().equals(text(source, "arguments")))
                            throw invalid("mismatched completed tool");
                        item.ended = true;
                    }
                }
                case "response.completed" -> {
                    JsonNode response = node.path("response");
                    inspectResponse(response);
                    if (!text(response, "status").equals("completed")
                            || items.values().stream()
                                    .anyMatch(
                                            item ->
                                                    item.kind.equals("function_call")
                                                            && !item.ended))
                        throw invalid("incomplete Responses turn");
                    var finalCalls = new HashSet<String>();
                    for (JsonNode output : response.path("output")) {
                        inspectCompletedItem(output);
                        if (!text(output, "type").equals("function_call")) continue;
                        Item streamed = itemIds.get(text(output, "id"));
                        if (streamed == null
                                || !streamed.ended
                                || !streamed.kind.equals("function_call")
                                || !streamed.callId.equals(text(output, "call_id"))
                                || !streamed.name.equals(text(output, "name"))
                                || !streamed.arguments.toString().equals(text(output, "arguments"))
                                || !finalCalls.add(streamed.callId))
                            throw invalid("unstreamed or changed completed tool");
                    }
                    if (response.has("output") && !finalCalls.equals(callIds))
                        throw invalid("completed tool set differs from streamed tools");
                    terminal = true;
                }
                default -> throw invalid("unsupported or failed Responses event");
            }
        }

        private void inspectResponse(JsonNode response) {
            if (!response.isObject()
                    || response.hasNonNull("error")
                    || response.hasNonNull("incomplete_details"))
                throw invalid("invalid or incomplete response");
            JsonNode output = response.path("output");
            if (output.isMissingNode()) return;
            if (!output.isArray() || output.size() > 64) throw invalid("invalid response output");
            for (JsonNode item : output) inspectResponseItem(item);
        }

        private void inspectResponseItem(JsonNode item) {
            switch (text(item, "type")) {
                case "function_call" -> {
                    rejectFields(item, "namespace");
                    identifier(text(item, "call_id"), 128);
                    identifier(text(item, "name"), 64);
                    text(item, "arguments");
                }
                case "message" -> {
                    JsonNode content = item.path("content");
                    if (content.isMissingNode()) return;
                    if (!content.isArray() || content.size() > 64)
                        throw invalid("invalid response message");
                    for (JsonNode part : content) inspectPart(part);
                }
                default -> throw invalid("unsupported response output item");
            }
        }

        private void inspectCompletedItem(JsonNode item) {
            inspectResponseItem(item);
            String status = text(item, "status");
            if (!status.isEmpty() && !status.equals("completed"))
                throw invalid("incomplete output item");
        }

        private void inspectPart(JsonNode part) {
            if (!text(part, "type").equals("output_text"))
                throw invalid("unsupported response content");
            rejectFields(part, "annotations");
            text(part, "text");
        }

        private void gemini(JsonNode node) {
            if (present(node.path("promptFeedback").path("blockReason")))
                throw invalid("blocked Gemini prompt");
            JsonNode candidates = node.path("candidates");
            if (candidates.isMissingNode()) {
                if (!node.path("usageMetadata").isObject())
                    throw invalid("missing Gemini candidate");
                return;
            }
            if (!candidates.isArray() || candidates.size() > 1)
                throw invalid("invalid Gemini candidates");
            for (JsonNode candidate : candidates) {
                index(candidate, "index", 0, 0);
                rejectFields(candidate, "groundingMetadata", "citationMetadata");
                JsonNode parts = candidate.path("content").path("parts");
                if (!parts.isMissingNode()) {
                    if (!parts.isArray() || parts.size() > 64)
                        throw invalid("invalid Gemini parts");
                    for (JsonNode part : parts) {
                        if (part.path("thought").asBoolean()
                                || present(part.path("thoughtSignature")))
                            throw invalid("unsupported Gemini reasoning");
                        if (part.has("text") && part.size() == 1) text(part, "text");
                        else if (part.has("functionCall") && part.size() == 1) {
                            JsonNode call = part.path("functionCall");
                            String id = text(call, "id");
                            if (id.isEmpty())
                                id = "gemini_" + toolCount; // Only an internal uniqueness check;
                            // Connect owns the public generated
                            // id.
                            tool(id, text(call, "name"));
                            JsonNode args = call.path("args");
                            if (!args.isMissingNode()
                                    && (!args.isObject() || args.toString().length() > 16384))
                                throw invalid("invalid Gemini tool arguments");
                        } else throw invalid("unsupported Gemini part");
                    }
                }
                String reason = text(candidate, "finishReason");
                if (!reason.isEmpty()) {
                    if (!reason.equals("STOP")) throw invalid("incomplete Gemini turn");
                    terminal = true;
                }
            }
        }

        private Item tool(String id, String name) {
            identifier(id, 128);
            identifier(name, 64);
            if (toolCount >= 16 || !callIds.add(id)) throw invalid("too many or duplicate tools");
            return new Item("function_call", id, name, toolCount++);
        }

        private Item item(JsonNode node, String field) {
            Item item = items.get(index(node, field, -1, 63));
            if (item == null) throw invalid("missing source item");
            return item;
        }

        private Item responseTool(JsonNode node) {
            Item item = itemIds.get(text(node, "item_id"));
            if (node.has("output_index")) {
                Item indexed = item(node, "output_index");
                if (item != null && item != indexed) throw invalid("mismatched tool index");
                item = indexed;
            }
            if (item == null || !item.kind.equals("function_call"))
                throw invalid("missing source tool");
            return item;
        }

        private ArrayList<JsonNode> converted(List<ConversionResult> converted) {
            var result = new ArrayList<JsonNode>(converted.size());
            for (var conversion : converted) {
                JsonNode node = parse(conversion.json());
                ((ObjectNode) node)
                        .remove("usage"); // Never convert absent upstream usage into synthetic
                // zeroes.
                for (JsonNode choice : node.path("choices")) {
                    for (JsonNode call : choice.path("delta").path("tool_calls")) {
                        if (format == Format.OPENAI_CHAT) continue;
                        int index = index(call, "index", -1, 15);
                        String id = text(call, "id");
                        String previous = emittedIds.get(index);
                        if (previous == null) {
                            identifier(id, 128);
                            emittedIds.put(index, id);
                        } else {
                            if (!id.isEmpty() && !previous.equals(id))
                                throw invalid("changed converted tool id");
                            ((ObjectNode) call).remove("id");
                            ((ObjectNode) call).remove("type");
                        }
                    }
                }
                result.add(node);
            }
            return result;
        }

        private void rejectDiagnostics() {
            // All stream diagnostics currently describe semantic loss (reasoning, artifacts, late
            // events, etc.).
            // SAFE is a request-only policy in Connect; explicitly fail closed on response loss as
            // well.
            if (!state.diagnostics().isEmpty())
                throw invalid("unsupported model stream conversion");
        }

        private JsonNode nativeUsage(JsonNode node) {
            if (format == Format.CLAUDE && text(node, "type").equals("message_start"))
                return node.path("message").path("usage");
            if (format == Format.OPENAI_RESPONSES) return node.path("response").path("usage");
            return node.path(format == Format.GEMINI ? "usageMetadata" : "usage");
        }

        private boolean captureUsage(JsonNode usage) {
            if (usage.isMissingNode() || usage.isNull()) return false;
            if (!usage.isObject()) throw invalid("invalid model usage");
            var merged = usageParts.deepCopy();
            List<String> keys =
                    switch (format) {
                        case OPENAI_CHAT ->
                                List.of(
                                        "prompt_tokens",
                                        "completion_tokens",
                                        "prompt_cache_hit_tokens",
                                        "prompt_cache_miss_tokens");
                        case OPENAI_RESPONSES -> List.of("input_tokens", "output_tokens");
                        case CLAUDE ->
                                List.of(
                                        "input_tokens",
                                        "output_tokens",
                                        "cache_read_input_tokens",
                                        "cache_creation_input_tokens");
                        case GEMINI ->
                                List.of(
                                        "promptTokenCount",
                                        "candidatesTokenCount",
                                        "thoughtsTokenCount");
                    };
            boolean changed = mergeCounters(usage, merged, keys);
            if (format == Format.CLAUDE && usage.has("cache_creation")) {
                JsonNode creation = usage.path("cache_creation");
                if (!creation.isObject()) throw invalid("invalid cache usage");
                var cache =
                        merged.path("cache_creation").isObject()
                                ? (ObjectNode) merged.path("cache_creation")
                                : json.createObjectNode();
                changed |=
                        mergeCounters(
                                creation,
                                cache,
                                List.of("ephemeral_5m_input_tokens", "ephemeral_1h_input_tokens"));
                merged.set("cache_creation", cache);
            }
            // Preserve only cache counters. Malformed optional cache data is retained for the
            // accounting layer to mark INVALID; it must not turn valid business output into
            // failure.
            for (String detail : List.of("prompt_tokens_details", "input_tokens_details")) {
                if (usage.path(detail).has("cached_tokens")) {
                    var cache = json.createObjectNode();
                    cache.set("cached_tokens", usage.path(detail).get("cached_tokens"));
                    merged.set(detail, cache);
                }
            }
            if (usage.has("cache_write_input_tokens"))
                merged.set("cache_write_input_tokens", usage.get("cache_write_input_tokens"));
            if (usage.has("cachedContentTokenCount"))
                merged.set("cachedContentTokenCount", usage.get("cachedContentTokenCount"));
            String inputKey =
                    switch (format) {
                        case OPENAI_CHAT -> "prompt_tokens";
                        case GEMINI -> "promptTokenCount";
                        default -> "input_tokens";
                    };
            String outputKey =
                    switch (format) {
                        case OPENAI_CHAT -> "completion_tokens";
                        case GEMINI -> "candidatesTokenCount";
                        default -> "output_tokens";
                    };
            boolean chatCacheInput =
                    format == Format.OPENAI_CHAT
                            && !merged.has("prompt_tokens")
                            && merged.has("prompt_cache_hit_tokens")
                            && merged.has("prompt_cache_miss_tokens");
            if ((merged.has(inputKey) || chatCacheInput) && merged.has(outputKey)) {
                try {
                    long input =
                            chatCacheInput
                                    ? Math.addExact(
                                            merged.path("prompt_cache_hit_tokens").asLong(),
                                            merged.path("prompt_cache_miss_tokens").asLong())
                                    : merged.path(inputKey).asLong();
                    long output = merged.path(outputKey).asLong();
                    if (format == Format.CLAUDE) {
                        long write =
                                merged.has("cache_creation_input_tokens")
                                        ? merged.path("cache_creation_input_tokens").asLong()
                                        : Math.addExact(
                                                merged.path("cache_creation")
                                                        .path("ephemeral_5m_input_tokens")
                                                        .asLong(),
                                                merged.path("cache_creation")
                                                        .path("ephemeral_1h_input_tokens")
                                                        .asLong());
                        input =
                                Math.addExact(
                                        input,
                                        Math.addExact(
                                                merged.path("cache_read_input_tokens").asLong(),
                                                write));
                    }
                    if (format == Format.GEMINI)
                        output = Math.addExact(output, merged.path("thoughtsTokenCount").asLong());
                    latestUsage =
                            json.createObjectNode()
                                    .put("prompt_tokens", input)
                                    .put("completion_tokens", output)
                                    .put("total_tokens", Math.addExact(input, output));
                    JsonNode cached = merged.path("prompt_tokens_details").path("cached_tokens");
                    if (cached.isMissingNode())
                        cached = merged.path("input_tokens_details").path("cached_tokens");
                    if (cached.isMissingNode()) cached = merged.path("prompt_cache_hit_tokens");
                    if (cached.isMissingNode()) cached = merged.path("cache_read_input_tokens");
                    if (cached.isMissingNode()) cached = merged.path("cachedContentTokenCount");
                    if (!cached.isMissingNode()) {
                        var details = json.createObjectNode();
                        details.set("cached_tokens", cached);
                        ((ObjectNode) latestUsage).set("prompt_tokens_details", details);
                    }
                    if (merged.has("cache_write_input_tokens"))
                        ((ObjectNode) latestUsage)
                                .set(
                                        "cache_write_input_tokens",
                                        merged.get("cache_write_input_tokens"));
                    else if (format == Format.CLAUDE
                            && (merged.has("cache_creation_input_tokens")
                                    || merged.has("cache_creation"))) {
                        long written =
                                merged.has("cache_creation_input_tokens")
                                        ? merged.path("cache_creation_input_tokens").asLong()
                                        : Math.addExact(
                                                merged.path("cache_creation")
                                                        .path("ephemeral_5m_input_tokens")
                                                        .asLong(),
                                                merged.path("cache_creation")
                                                        .path("ephemeral_1h_input_tokens")
                                                        .asLong());
                        ((ObjectNode) latestUsage).put("cache_write_input_tokens", written);
                    }

                } catch (ArithmeticException overflow) {
                    throw invalid("model usage overflow");
                }
            }
            usageParts = merged;
            return changed;
        }

        private JsonNode usageEvent() {
            var node = json.createObjectNode();
            node.putArray("choices");
            node.set("usage", latestUsage);
            return node;
        }

        private static boolean mergeCounters(
                JsonNode source, ObjectNode target, List<String> keys) {
            boolean changed = false;
            for (String key : keys)
                if (source.has(key)) {
                    JsonNode value = source.path(key);
                    if (!value.isIntegralNumber()
                            || !value.canConvertToLong()
                            || value.longValue() < 0) throw invalid("invalid model usage");
                    target.put(key, value.longValue());
                    changed = true;
                }
            return changed;
        }

        private JsonNode argumentsEvent(int index, String arguments) {
            var node = json.createObjectNode();
            var call =
                    node.putArray("choices")
                            .addObject()
                            .put("index", 0)
                            .putObject("delta")
                            .putArray("tool_calls")
                            .addObject()
                            .put("index", index);
            call.putObject("function").put("arguments", arguments);
            return node;
        }

        private JsonNode parse(String data) {
            try {
                JsonNode node = json.readTree(data);
                if (node == null || !node.isObject())
                    throw invalid("model event must be an object");
                return node;
            } catch (java.io.IOException invalid) {
                throw invalid("invalid model JSON");
            }
        }
    }

    private static final class Item {
        final String kind, callId, name;
        final int toolIndex;
        final StringBuilder arguments = new StringBuilder();
        boolean ended;

        Item(String kind, String callId, String name, int toolIndex) {
            this.kind = kind;
            this.callId = callId;
            this.name = name;
            this.toolIndex = toolIndex;
        }

        void append(String fragment) {
            if (fragment.length() > 16384 - arguments.length())
                throw invalid("oversized tool arguments");
            arguments.append(fragment);
        }
    }

    private static int index(JsonNode node, String field, int missing, int max) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() && missing >= 0) return missing;
        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.intValue() < 0
                || value.intValue() > max) throw invalid("invalid source index");
        return value.intValue();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) return "";
        if (!value.isTextual()) throw invalid("invalid source text");
        return value.textValue();
    }

    private static boolean present(JsonNode value) {
        return !value.isMissingNode()
                && !value.isNull()
                && !(value.isContainerNode() && value.isEmpty())
                && !(value.isTextual() && value.textValue().isEmpty());
    }

    private static void rejectFields(JsonNode node, String... fields) {
        for (String field : fields)
            if (present(node.path(field))) throw invalid("unsupported provider content");
    }

    private static void identifier(String value, int max) {
        if (!value.matches("[A-Za-z0-9_-]{1," + max + "}")) throw invalid("invalid tool metadata");
    }

    private static IllegalStateException invalid(String message) {
        return new IllegalStateException(message);
    }
}
