package org.streamagent.sdk.v1;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.time.Duration;
import java.net.*;
import static org.junit.jupiter.api.Assertions.*;
class CapacityTest {
 static Map<String,Object> bucket(String name,int active,int limit){return Map.of("resource",name,"active",active,"limit",limit,"available",Math.max(0,limit-active),"can_submit",active<limit);}
 @Test void validatesAdvisoryCapacity(){
  var value=new HashMap<String,Object>(Map.of("protocol_version","1","advisory",true,"tasks",bucket("tasks",4,16),"executions",bucket("executions",1,16),"max_running",4,"dispatch_available",0));
  assertEquals(0,ExecutionCapacity.parse(value).dispatchAvailable());value.put("dispatch_available",5);assertThrows(ProtocolException.class,()->ExecutionCapacity.parse(value));
 }
 @Test void capacityTransportRejectsWritesAndForeignPaths()throws Exception {
  var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/api/v1/capacity",e->{assertEquals("GET",e.getRequestMethod());byte[] data="{}".getBytes();e.sendResponseHeaders(200,data.length);e.getResponseBody().write(data);e.close();});server.start();
  try(var client=new AgentHttp(URI.create("http://127.0.0.1:"+server.getAddress().getPort()),true,"test",Duration.ofSeconds(2),8192)){
   var identity=new V1Protocol.Identity("tenant","user");assertEquals(200,client.capacity(identity,Duration.ofSeconds(3)).get().statusCode());
   assertThrows(ProtocolException.class,()->client.request("POST","/api/v1/capacity",null,null,identity,Duration.ofSeconds(3)));
  }finally{server.stop(0);}
 }
}
