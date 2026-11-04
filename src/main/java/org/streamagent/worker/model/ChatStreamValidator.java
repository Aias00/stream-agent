package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.JsonNode;
import org.streamagent.domain.model.Models.*;
import java.util.*;

/** Bounded canonical turn validation, shared by direct and converted protocols. */
final class ChatStreamValidator {
    private static final com.fasterxml.jackson.databind.ObjectReader ARGUMENTS =
        new com.fasterxml.jackson.databind.ObjectMapper(com.fasterxml.jackson.core.JsonFactory.builder()
            .enable(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .streamReadConstraints(com.fasterxml.jackson.core.StreamReadConstraints.builder().maxNestingDepth(32).build()).build())
            .readerFor(JsonNode.class).with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    final boolean toolsAllowed;
    final SortedMap<Integer,CallParts> calls=new TreeMap<>();
    boolean done;
    String finishReason="";
    int textLength;
    ChatStreamValidator(boolean toolsAllowed){this.toolsAllowed=toolsAllowed;}
    String accept(JsonNode choice) {
        if(choice.isMissingNode())return ""; // Usage-only SSE chunk.
        if(choice.path("index").asInt(0)!=0)throw new IllegalStateException("unexpected choice");
        var delta=choice.path("delta");String text=delta.path("content").asText("");
        var fragments=delta.path("tool_calls");
        if(!finishReason.isEmpty() && (!text.isEmpty() || !fragments.isMissingNode() && !fragments.isNull()))throw new IllegalStateException("delta after turn completion");
        textLength+=text.length();if(textLength>65536)throw new IllegalStateException("oversized model turn");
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
            if(reason.equals("length"))throw new org.streamagent.domain.model.ModelFailure(org.streamagent.domain.model.ModelFailure.Kind.MODEL_OUTPUT_LIMIT);
            if(reason.equals("content_filter"))throw new org.streamagent.domain.model.ModelFailure(org.streamagent.domain.model.ModelFailure.Kind.MODEL_CONTENT_FILTERED);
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
            try {
                JsonNode parsed = ARGUMENTS.readValue(arguments.toString());
                if (parsed == null || !parsed.isObject()) throw new IllegalStateException("tool arguments must be a JSON object");
            } catch (java.io.IOException invalid) {
                throw new IllegalStateException("invalid or incomplete tool arguments");
            }
            return new ToolCall(id.toString(),type.toString(),new FunctionCall(name.toString(),arguments.toString()));
        }
    }
}
