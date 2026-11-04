package org.streamagent.sdk.v1;

import java.util.Map;
import java.util.Set;

/** Separate conversation receipts: never reinterpret these as zero-history structured Task results. */
public final class ConversationProtocol {
 private ConversationProtocol(){}
 public record Snapshot(String id,String status,String capabilityId,String version,long expiresAt,long cursor){}
 public record Turn(String id,String runId,String status,boolean replayed){}
 public static Snapshot snapshot(Map<String,Object> value,String expectedId,String capability,String version){
  String id=text(value,"id"),state=text(value,"status"),cap=text(value,"capability_id"),v=text(value,"capability_version");uuid(id);
  if(expectedId!=null && !expectedId.equals(id) || capability!=null && !capability.equals(cap) || version!=null && !version.equals(v)
      || !Set.of("OPEN","CLOSED","EXPIRED").contains(state))throw new ProtocolException("INVALID_CONVERSATION");
  long expiry=number(value,"expires_at"),cursor=number(value,"event_cursor");if(expiry<1 || cursor<0)throw new ProtocolException("INVALID_CONVERSATION");
  return new Snapshot(id,state,cap,v,expiry,cursor);
 }
 public static Turn turn(Map<String,Object> value,String expectedTurn){
  String id=text(value,"turn_id"),run=text(value,"run_id"),state=text(value,"status");uuid(id);uuid(run);
  if(expectedTurn!=null && !expectedTurn.equals(id) || !Set.of("CREATED","RUNNING","COMPLETED","FAILED","CANCELLED","RECOVERY_REQUIRED").contains(state)
      || !(value.get("replayed") instanceof Boolean))throw new ProtocolException("INVALID_CONVERSATION_TURN");
  return new Turn(id,run,state,(Boolean)value.get("replayed"));
 }
 private static String text(Map<String,Object> value,String name){if(value==null || !(value.get(name) instanceof String text))throw new ProtocolException("INVALID_CONVERSATION");return text;}
 private static void uuid(String id){V1Protocol.sequence(id,id+":1");}
 private static long number(Map<String,Object> value,String name){Object v=value.get(name);if(!(v instanceof Number n))throw new ProtocolException("INVALID_CONVERSATION");try{long result=new java.math.BigDecimal(n.toString()).longValueExact();if(result<0)throw new ArithmeticException();return result;}catch(ArithmeticException|NumberFormatException invalid){throw new ProtocolException("INVALID_CONVERSATION");}}
}
