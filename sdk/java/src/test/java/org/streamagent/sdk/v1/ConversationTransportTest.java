package org.streamagent.sdk.v1;

import org.junit.jupiter.api.Test;
import java.net.URI;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class ConversationTransportTest {
 @Test void receiptBindingRejectsForeignIdsAndFractionalCursors(){
  String id="11111111-1111-4111-8111-111111111111";
  var receipt=new java.util.HashMap<String,Object>(java.util.Map.of("id",id,"status","OPEN","capability_id","chat","capability_version","1","expires_at",123L,"event_cursor",0L));
  assertEquals(id,ConversationProtocol.snapshot(receipt,id,"chat","1").id());
  assertThrows(ProtocolException.class,()->ConversationProtocol.snapshot(receipt,"22222222-2222-4222-8222-222222222222","chat","1"));
  receipt.put("event_cursor",0.5);assertThrows(ProtocolException.class,()->ConversationProtocol.snapshot(receipt,id,"chat","1"));
 }
 @Test void conversationFamilyKeepsIdentityAndDoesNotBroadenTaskPaths()throws Exception{
  var path=new AtomicReference<String>();var tenant=new AtomicReference<String>();
  var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/api/v1/conversations",exchange->{path.set(exchange.getRequestURI().toString());tenant.set(exchange.getRequestHeaders().getFirst("X-Agent-Tenant"));exchange.getRequestBody().readAllBytes();byte[] bytes="{}".getBytes();exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();});server.start();
  try(var http=new AgentHttp(URI.create("http://127.0.0.1:"+server.getAddress().getPort()),true,"private-key",Duration.ofSeconds(1),16384)){
   var identity=new V1Protocol.Identity("household","person");
   assertEquals(200,http.conversationRequest("POST","/api/v1/conversations","{}".getBytes(),"stable-key",identity,Duration.ofSeconds(5)).get().statusCode());
   assertEquals("/api/v1/conversations",path.get());assertEquals("household",tenant.get());
   String id="11111111-1111-4111-8111-111111111111",operation="22222222-2222-4222-8222-222222222222";
   for(String resource:new String[]{"inputs/"+operation,"operations/"+operation,"user-memory","deliveries"})assertEquals(200,http.conversationRequest("GET","/api/v1/conversations/"+id+"/"+resource,null,null,identity,Duration.ofSeconds(5)).get().statusCode());
   assertEquals(200,http.conversationRequest("POST","/api/v1/conversations/"+id+"/inputs/"+operation+"/submit",null,"original-end",identity,Duration.ofSeconds(5)).get().statusCode());
   assertEquals(200,http.conversationRequest("PUT","/api/v1/conversations/"+id+"/user-memory/drink","{}".getBytes(),null,identity,Duration.ofSeconds(5)).get().statusCode());
   assertEquals(200,http.conversationRequest("DELETE","/api/v1/conversations/"+id+"/user-memory/drink?expected_version=1",null,null,identity,Duration.ofSeconds(5)).get().statusCode());
   assertThrows(ProtocolException.class,()->http.conversationRequest("DELETE","/api/v1/conversations/"+id+"/user-memory/drink?expected_version=1&url=evil",null,null,identity,Duration.ofSeconds(5)));
   assertThrows(ProtocolException.class,()->http.request("GET","/api/v1/conversations",null,null,identity,Duration.ofSeconds(5)));
   assertThrows(ProtocolException.class,()->http.conversationRequest("GET","/api/v1/conversations/../../tasks",null,null,identity,Duration.ofSeconds(5)));
  }finally{server.stop(0);}
 }
}
