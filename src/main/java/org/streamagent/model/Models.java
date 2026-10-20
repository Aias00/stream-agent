package org.streamagent.model;

import reactor.core.publisher.*;
import java.util.List;

public interface Models {
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    record Message(String role,String content,List<ToolCall> tool_calls,String tool_call_id) {
        public Message(String role,String content){this(role,content,null,null);}
    }
    record FunctionCall(String name,String arguments){}
    record ToolCall(String id,String type,FunctionCall function){}
    record FunctionSpec(String name,String description,com.fasterxml.jackson.databind.JsonNode parameters){}
    record ToolSpec(String type,FunctionSpec function){}
    record Plan(String content,List<ToolCall> calls){}
    default Mono<Plan> plan(List<Message> messages,List<ToolSpec> tools){return Mono.just(new Plan("",List.of()));}
    Flux<String> chat(List<Message> messages);
    Mono<String> transcribe(byte[] pcm16);
    /** PCM16 little-endian, mono, 24000 Hz. Empty in fake mode. */
    Flux<byte[]> synthesize(String text);
    String mode();
}
