package org.streamagent.sdk.v1;

import java.util.Map;

/** Application aggregate snapshot, advisory and never a distributed reservation. */
public record ExecutionCapacity(Bucket tasks,Bucket executions,int maxRunning,int dispatchAvailable) {
  public record Bucket(String resource,int active,int limit,int available,boolean canSubmit){}
  private static int integer(Object value){
    if(!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long))throw new ProtocolException("INVALID_CAPACITY");
    long n=((Number)value).longValue();if(n<0 || n>Integer.MAX_VALUE)throw new ProtocolException("INVALID_CAPACITY");return (int)n;
  }
  private static Bucket bucket(Object value,String name){
    if(!(value instanceof Map<?,?> v) || !name.equals(v.get("resource")))throw new ProtocolException("INVALID_CAPACITY");
    int active=integer(v.get("active")),limit=integer(v.get("limit")),available=integer(v.get("available"));
    if(limit<1 || available!=Math.max(0,limit-active) || !Boolean.valueOf(available>0).equals(v.get("can_submit")))throw new ProtocolException("INVALID_CAPACITY");
    return new Bucket(name,active,limit,available,available>0);
  }
  public static ExecutionCapacity parse(Map<String,Object> value){
    if(value==null || !"1".equals(value.get("protocol_version")) || !Boolean.TRUE.equals(value.get("advisory")))throw new ProtocolException("INVALID_CAPACITY");
    int running=integer(value.get("max_running")),available=integer(value.get("dispatch_available"));
    if(running<1 || available>running)throw new ProtocolException("INVALID_CAPACITY");
    return new ExecutionCapacity(bucket(value.get("tasks"),"tasks"),bucket(value.get("executions"),"executions"),running,available);
  }
}
