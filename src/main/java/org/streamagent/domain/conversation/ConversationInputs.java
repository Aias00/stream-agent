package org.streamagent.domain.conversation;

import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import java.util.*;

/** Durable recognition lifecycle, including attempts which never create a model Run. */
@Component
@ConditionalOnProperty(name={"agent.api.enabled","agent.api.conversations-enabled"},havingValue="true")
public class ConversationInputs {
    private final Conversations conversations;private final JdbcTemplate db;private final DurableStore store;private final ApiAccess access;
    public ConversationInputs(Conversations conversations,JdbcTemplate db,DurableStore store,ApiAccess access){this.conversations=conversations;this.db=db;this.store=store;this.access=access;}
    public record Input(String id,SpeechPolicy policy){}
    public Input start(Conversations.Connection connection,String command){return conversations.command(connection.caller(),"conversations:write",()->{
        var row=conversations.owned(connection.caller(),connection.conversationId());check(connection,row);
        var speech=conversations.forSession(connection.binding().sessionId()).speech();
        if(speech==null || speech.recognition()!=SpeechPolicy.Recognition.STREAMING)throw new ApiProblem(422,"STREAMING_ASR_NOT_PUBLISHED");
        if(command==null || !command.matches("[A-Za-z0-9_.:-]{1,128}"))throw new ApiProblem(400,"INVALID_IDEMPOTENCY_KEY");
        String key=ApiAccess.hash(access.scopeKey(connection.caller(),command));
        if(db.queryForObject("SELECT COUNT(*) FROM agent_conversation_input WHERE conversation_id=? AND idempotency_hash=?",Integer.class,connection.conversationId(),key)>0)throw new ApiProblem(409,"AUDIO_INPUT_ALREADY_EXISTS");
        var caller=connection.caller();long at=store.now();
        db.update("UPDATE agent_conversation_input SET status='ABANDONED',error_code='STALE_CONNECTION',finished_at=? WHERE conversation_id=? AND status IN ('STREAMING','FINALIZED') AND connection_epoch<>?",at,connection.conversationId(),connection.binding().epoch());
        if(db.queryForObject("SELECT COUNT(*) FROM agent_conversation_input WHERE client_id=? AND status IN ('STREAMING','FINALIZED') AND deadline>?",Integer.class,caller.clientId(),at)>=4 || db.queryForObject("SELECT COUNT(*) FROM agent_conversation_input WHERE client_id=? AND business_tenant=? AND business_subject=? AND status IN ('STREAMING','FINALIZED') AND deadline>?",Integer.class,caller.clientId(),caller.businessTenant(),caller.businessSubject(),at)>=1)throw new ApiProblem(429,"ASR_CONCURRENCY_LIMITED");
        if(db.queryForObject("SELECT COUNT(*) FROM agent_conversation_input WHERE conversation_id=?",Integer.class,connection.conversationId())>=512)throw new ApiProblem(429,"AUDIO_INPUT_LIMITED");
        access.admitSocketCommand(caller);String id=UUID.randomUUID().toString();
        db.update("INSERT INTO agent_conversation_input(input_id,conversation_id,client_id,business_tenant,business_subject,idempotency_hash,connection_epoch,status,started_at,deadline) VALUES(?,?,?,?,?,?,?,'STREAMING',?,?)",id,connection.conversationId(),caller.clientId(),caller.businessTenant(),caller.businessSubject(),key,connection.binding().epoch(),at,at+(speech.maxInputSeconds()+speech.totalSeconds())*1000L);
        return new Input(id,speech);
    });}
    private void check(Conversations.Connection connection,Map<String,Object> row){if(!"OPEN".equals(row.get("status")) || ((Number)row.get("expires_at")).longValue()<=store.now())throw new ApiProblem(409,"CONVERSATION_CLOSED");if(!store.owns(connection.binding()))throw new ApiProblem(409,"STALE_CONNECTION");}
    private Map<String,Object> current(Conversations.Connection connection,String id){check(connection,conversations.owned(connection.caller(),connection.conversationId()));var rows=db.queryForList("SELECT * FROM agent_conversation_input WHERE input_id=? AND conversation_id=? AND connection_epoch=? FOR UPDATE",id,connection.conversationId(),connection.binding().epoch());if(rows.isEmpty())throw new ApiProblem(404,"CONVERSATION_INPUT_NOT_FOUND");var row=rows.getFirst();if(((Number)row.get("deadline")).longValue()<=store.now())throw new ApiProblem(408,"ASR_DEADLINE_EXCEEDED");return row;}
    public void partial(Conversations.Connection connection,Input input,Runnable emit){conversations.command(connection.caller(),"conversations:write",()->{var row=current(connection,input.id());if(!"STREAMING".equals(row.get("status")))throw new ApiProblem(409,"AUDIO_INPUT_NOT_ACTIVE");emit.run();return null;});}
    public void append(Conversations.Connection connection,Input input,int bytes){conversations.command(connection.caller(),"conversations:write",()->{
        var row=current(connection,input.id());if(!"STREAMING".equals(row.get("status")))throw new ApiProblem(409,"AUDIO_INPUT_NOT_ACTIVE");
        if(bytes<2 || bytes>4800 || bytes%2!=0 || ((Number)row.get("audio_bytes")).longValue()+bytes>input.policy().maxInputSeconds()*32000L || store.now()-((Number)row.get("started_at")).longValue()>input.policy().maxInputSeconds()*1000L)throw new ApiProblem(413,"AUDIO_INPUT_LIMITED");
        db.update("UPDATE agent_conversation_input SET audio_bytes=audio_bytes+? WHERE input_id=?",bytes,input.id());return null;
    });}
    public Conversations.Turn submit(Conversations.Connection connection,Input input,String command,String text,String parent){return conversations.command(connection.caller(),"conversations:write",()->{
        var row=current(connection,input.id());
        if(command==null || !command.matches("[A-Za-z0-9_.:-]{1,128}"))throw new ApiProblem(400,"INVALID_IDEMPOTENCY_KEY");
        String endKey=ApiAccess.hash(access.scopeKey(connection.caller(),command));
        if(row.get("final_idempotency_hash")!=null && !endKey.equals(row.get("final_idempotency_hash")))throw new ApiProblem(409,"IDEMPOTENCY_CONFLICT");
        if("SUBMITTED".equals(row.get("status")) && !Objects.equals(text,row.get("transcript")))throw new ApiProblem(409,"ASR_FINAL_CONFLICT");
        if("SUBMITTED".equals(row.get("status")))return new Conversations.Turn((String)row.get("turn_id"),(String)row.get("run_id"),store.run((String)row.get("run_id")).status(),true);
        if(!Set.of("STREAMING","FINALIZED").contains(row.get("status")) || text==null || text.isBlank() || text.length()>4000 || ((Number)row.get("audio_bytes")).longValue()==0)throw new ApiProblem(409,"INVALID_ASR_FINAL");
        if("FINALIZED".equals(row.get("status")) && !text.equals(row.get("transcript")))throw new ApiProblem(409,"ASR_FINAL_CONFLICT");
        if(db.queryForObject("SELECT COUNT(*) FROM agent_conversation_input WHERE conversation_id=? AND final_idempotency_hash=? AND input_id<>?",Integer.class,connection.conversationId(),endKey,input.id())>0)throw new ApiProblem(409,"IDEMPOTENCY_CONFLICT");
        db.update("UPDATE agent_conversation_input SET status='FINALIZED',transcript=?,final_idempotency_hash=? WHERE input_id=?",text,endKey,input.id());
        var turn=conversations.turn(connection.caller(),connection.conversationId(),"asr:"+input.id(),text,null,parent,connection);
        store.sessionTransaction(connection.binding().sessionId(),()->{store.append(connection.binding().sessionId(),org.streamagent.proto.ServerEvent.newBuilder().setType("transcript.final").setGenerationId(turn.runId()).setText(text));return null;});
        db.update("UPDATE agent_conversation_input SET status='SUBMITTED',turn_id=?,run_id=?,finished_at=? WHERE input_id=?",turn.id(),turn.runId(),store.now(),input.id());return turn;
    });}
    public void terminate(String id,String code){store.transaction(()->{db.update("UPDATE agent_conversation_input SET status=?,error_code=?,finished_at=? WHERE input_id=? AND status IN ('STREAMING','FINALIZED')",code.equals("CANCELLED")?"CANCELLED":"FAILED",code,store.now(),id);return null;});}
    public Map<String,Object> view(ApiAccess.Principal caller,String conversation,String id){return conversations.command(caller,"conversations:read",()->{
        conversations.owned(caller,conversation);var rows=db.queryForList("SELECT input_id,status,audio_bytes,transcript,turn_id,run_id,started_at,finished_at,error_code FROM agent_conversation_input WHERE input_id=? AND conversation_id=?",id,conversation);if(rows.isEmpty())throw new ApiProblem(404,"CONVERSATION_INPUT_NOT_FOUND");var result=new LinkedHashMap<String,Object>();rows.getFirst().forEach((k,v)->result.put(k.toLowerCase(Locale.ROOT),v));result.put("usage_source","audio_duration");result.put("audio_duration_ms",((Number)result.get("audio_bytes")).longValue()/32);result.put("provider_usage_available",false);return result;
    });}
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay=5000) public void expire(){db.update("UPDATE agent_conversation_input SET status='ABANDONED',error_code='ASR_DEADLINE_EXCEEDED',finished_at=? WHERE status IN ('STREAMING','FINALIZED') AND deadline<=?",store.now(),store.now());}
}
