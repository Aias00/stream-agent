package org.streamagent.sdk.v1;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;
class ExecutionTransportTest {
 @Test void executionAllowsOnlyExplicitTaskGet()throws Exception {
  var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/api/v1/tasks/",exchange->{assertEquals("GET",exchange.getRequestMethod());byte[] body="{}".getBytes();exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();});server.start();
  try(var http=new AgentHttp(URI.create("http://127.0.0.1:"+server.getAddress().getPort()),true,"key",Duration.ofSeconds(1),16384)) {
   String path="/api/v1/tasks/11111111-1111-4111-8111-111111111111/execution";var identity=new V1Protocol.Identity("tenant","subject");
   assertEquals(200,http.request("GET",path,null,null,identity,Duration.ofSeconds(3)).get().statusCode());
   assertThrows(ProtocolException.class,()->http.request("POST",path,"{}".getBytes(),"write",identity,Duration.ofSeconds(3)));
   assertThrows(ProtocolException.class,()->http.request("GET",path+"/other",null,null,identity,Duration.ofSeconds(3)));
  }finally{server.stop(0);}
 }
}
