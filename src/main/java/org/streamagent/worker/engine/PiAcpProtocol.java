package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.function.Consumer;
import org.streamagent.domain.execution.EngineEvent;

/** ACP v1 client; native evidence is a private extension, not inferred from end_turn. */
public final class PiAcpProtocol {
    private final PiRpcProtocol nativeProtocol;
    private final Consumer<String> rejected;
    private final Consumer<JsonNode> status;
    private volatile String session;
    private int phase;
    private boolean prompted, terminal;
    private EngineEvent.Settled settled;
    public PiAcpProtocol(Set<String> tools,Consumer<String> rejected,Consumer<JsonNode> status) {
        this(tools,rejected,status,org.streamagent.domain.execution.EngineToolPolicy.resourceOnly());
    }
    public PiAcpProtocol(Set<String> tools,Consumer<String> rejected,Consumer<JsonNode> status,org.streamagent.domain.execution.EngineToolPolicy policy) {
        this(tools,rejected,status,policy,ignored -> {});
    }
    PiAcpProtocol(
            Set<String> tools,
            Consumer<String> rejected,
            Consumer<JsonNode> status,
            org.streamagent.domain.execution.EngineToolPolicy policy,
            Consumer<PiRpcProtocol.ToolRejection> toolRejected) {
        this.nativeProtocol = new PiRpcProtocol(tools, rejected, policy, toolRejected);
        this.rejected = rejected;
        this.status = status;
    }
    public String sessionId(){return session;}
    public Map<String,Object> initialize() {
        if(phase!=0)throw failure("acp_initialize_repeated");phase=1;
        return request("initialize","initialize",Map.of("protocolVersion",1,"clientCapabilities",Map.of(),"clientInfo",Map.of("name","stream-agent","version","1")));
    }
    private static Map<String,Object> request(String id,String method,Map<String,Object> params) {
        return Map.of("jsonrpc","2.0","id",id,"method",method,"params",params);
    }
    public Map<String,Object> prompt(String text) {
        if(phase!=3 || prompted || terminal)throw failure("acp_prompt_repeated");prompted=true;
        return request("prompt","session/prompt",Map.of("sessionId",session,"prompt",List.of(Map.of("type","text","text",text))));
    }
    public Map<String,Object> cancel() {
        if(session==null)return Map.of("jsonrpc","2.0","method","session/cancel","params",Map.of("sessionId","uninitialized"));
        return Map.of("jsonrpc","2.0","method","session/cancel","params",Map.of("sessionId",session));
    }
    public List<EngineEvent> accept(JsonNode frame,Consumer<Map<String,Object>> send) {
        if(!frame.isObject() || !"2.0".equals(frame.path("jsonrpc").asText()) || terminal)throw failure("acp_frame_shape");
        if(frame.has("method")) {
            String method=frame.path("method").asText();
            if(frame.has("id"))throw failure("acp_client_authority_request"); // No external fs/terminal/permission grant.
            var params=frame.path("params");
            if(method.equals("_streamagent/pi_status")) {if(!params.path("record").isObject())throw failure("acp_status_shape");status.accept(params.path("record"));return List.of();}
            if(phase!=3 || !prompted || !Objects.equals(session,params.path("sessionId").asText()))throw failure("acp_session_scope");
            if(method.equals("session/update")) {
                String update=params.path("update").path("sessionUpdate").asText();
                if(!Set.of("agent_message_chunk","tool_call","tool_call_update").contains(update))throw failure("acp_update_type");
                return List.of(); // Authoritative text/tools/usage are validated below, without duplicate emission.
            }
            if(!method.equals("_streamagent/pi_event") || !params.path("record").isObject() || settled!=null)throw failure("acp_event_shape");
            status.accept(params.path("record"));
            var events=nativeProtocol.accept(params.path("record"));
            var result=new ArrayList<EngineEvent>();
            for(var event:events)if(event instanceof EngineEvent.Settled end)settled=end;else result.add(event);
            return List.copyOf(result);
        }
        if(frame.has("error")) {
            String reason=frame.path("error").path("message").asText();
            if(Set.of("PI_ACP_ACP_QUEUE_LIMIT","PI_ACP_FRAME_LIMIT","PI_ACP_ACP_OUTPUT_LIMIT","PI_ACP_TOOL_NOT_ALLOWED","PI_MODEL_OR_SETTLEMENT_FAILURE").contains(reason))
                throw failure(reason.toLowerCase(java.util.Locale.ROOT));
            throw failure("acp_response_error");
        }
        if(!frame.path("id").isTextual() || !frame.path("result").isObject())throw failure("acp_response_error");
        String id=frame.path("id").asText();var result=frame.path("result");
        if(phase==1 && id.equals("initialize")) {
            if(result.path("protocolVersion").asInt()!=1 || !result.path("agentCapabilities").isObject())throw failure("acp_version");
            phase=2;send.accept(request("session","session/new",Map.of("cwd","/run/streamagent","mcpServers",List.of())));return List.of();
        }
        if(phase==2 && id.equals("session")) {
            String identity=result.path("sessionId").asText();
            if(!identity.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}") || !"pi@1.5.2".equals(result.path("_meta").path("stream-agent/engine").asText()))throw failure("acp_session_identity");
            session=identity;phase=3;return List.of(new EngineEvent.Ready());
        }
        if(phase==3 && prompted && id.equals("prompt")) {
            if(settled==null || !Objects.equals(result.path("stopReason").asText(),settled.aborted()?"cancelled":"end_turn"))throw failure("acp_unproven_completion");
            terminal=true;return List.of(settled);
        }
        throw failure("acp_response_order");
    }
    private EngineEvent.Failure failure(String reason){rejected.accept(reason);return new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);}
}
