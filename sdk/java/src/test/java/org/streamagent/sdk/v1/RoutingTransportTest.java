package org.streamagent.sdk.v1;
import org.junit.jupiter.api.Test;
import java.net.*;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;
class RoutingTransportTest {
 @Test void routingFamilyRequiresBoundedLocalPathsCorrectMethodsAndStableDispatchKey()throws Exception {
  var server=com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);var calls=new java.util.concurrent.atomic.AtomicInteger();
  server.createContext("/api/v3/routes",exchange->{calls.incrementAndGet();assertEquals("team",exchange.getRequestHeaders().getFirst("X-Agent-Tenant"));if(exchange.getRequestURI().getPath().endsWith("dispatch"))assertEquals("stable",exchange.getRequestHeaders().getFirst("Idempotency-Key"));byte[] body="{}".getBytes();exchange.sendResponseHeaders(200,body.length);exchange.getResponseBody().write(body);exchange.close();});server.start();
  try(var client=new AgentHttp(URI.create("http://127.0.0.1:"+server.getAddress().getPort()),true,"test",Duration.ofSeconds(2),8192)){
   var who=new V1Protocol.Identity("team","alice");var timeout=Duration.ofSeconds(3);byte[] body="{\"text\":\"/review\"}".getBytes();
   assertEquals(200,client.routingRequest("POST","/api/v3/routes/preview",body,null,who,timeout).get().statusCode());assertEquals(200,client.routingRequest("POST","/api/v3/routes/dispatch",body,"stable",who,timeout).get().statusCode());
   assertThrows(ProtocolException.class,()->client.routingRequest("POST","/api/v3/routes/dispatch",body,null,who,timeout));assertThrows(ProtocolException.class,()->client.routingRequest("GET","https://foreign.test",null,null,who,timeout));assertThrows(ProtocolException.class,()->client.request("POST","/api/v3/routes/dispatch",body,"stable",who,timeout));assertEquals(2,calls.get());
  }finally{server.stop(0);}
 }
}
