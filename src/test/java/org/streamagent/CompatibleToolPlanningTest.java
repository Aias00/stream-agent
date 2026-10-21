package org.streamagent;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.streamagent.tools.ToolLedger;
import reactor.core.publisher.*;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import java.util.*;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

@org.springframework.test.annotation.DirtiesContext(classMode=org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={"agent.grpc.port=0","spring.datasource.url=jdbc:h2:mem:compatible-tools;MODE=MySQL;DB_CLOSE_DELAY=-1","agent.models.mode=compatible","agent.models.chat-model=fixture-tools","agent.tools.enabled=true","agent.tools.allowed=math_calculate","agent.tools.budget-ms=15000"})
class CompatibleToolPlanningTest {
    static final ObjectMapper JSON=new ObjectMapper();static final List<JsonNode> REQUESTS=new CopyOnWriteArrayList<>();
    static final AtomicInteger planningCancelled=new AtomicInteger();
    static final DisposableServer SERVER=HttpServer.create().host("127.0.0.1").port(0).route(routes->routes.post("/v1/chat/completions",(request,response)->request.receive().aggregate().asString().flatMapMany(body->{
        try {
            JsonNode value=JSON.readTree(body);REQUESTS.add(value);
            if(value.path("stream").asBoolean())return response.header("Content-Type","text/event-stream").sendString(Flux.just("data: {\"choices\":[{\"delta\":{\"content\":\"42\"},\"finish_reason\":\"stop\"}]}\n\n","data: {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":2}}\n\n","data: [DONE]\n\n"));
            if(body.contains("delayed-plan"))return response.header("Content-Type","application/json").sendString(Mono.just("{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"stop\"}]}").delayElement(Duration.ofSeconds(11)));
            if(body.contains("budget-timeout-plan"))return response.header("Content-Type","application/json").sendString(Mono.<String>never().doOnCancel(planningCancelled::incrementAndGet));
            if(body.contains("incomplete-plan"))return response.header("Content-Type","application/json").sendString(Mono.just("{\"choices\":[{\"message\":{\"content\":\"partial\"},\"finish_reason\":\"length\"}]}"));
            boolean hasResult=false;for(var message:value.path("messages"))if(message.path("role").asText().equals("tool"))hasResult=true;
            String reply=hasResult?"{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"stop\"}]}":"{\"choices\":[{\"message\":{\"content\":null,\"tool_calls\":[{\"id\":\"call_calc\",\"type\":\"function\",\"function\":{\"name\":\"math_calculate\",\"arguments\":\"{\\\"expression\\\":\\\"6 * 7\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}";
            return response.header("Content-Type","application/json").sendString(Mono.just(reply));
        }catch(Exception ex){return response.status(500).send();}
    }))).bindNow();
    @DynamicPropertySource static void configure(DynamicPropertyRegistry properties){properties.add("agent.models.base-url",()->"http://127.0.0.1:"+SERVER.port()+"/v1");}
    @AfterAll static void stop(){SERVER.disposeNow();}
    @LocalServerPort int port;
    @Autowired ToolLedger ledger;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @Test void slowPlanningUsesConfiguredBudgetInsteadOfFixedTenSeconds()throws Exception {
        try(var peer=new WirePeer(port)) {
            peer.text("delayed-plan");
            String run=peer.await("generation.started").path("run_id").asText();
            long deadline=System.nanoTime()+Duration.ofSeconds(20).toNanos();
            String status;
            do {
                status=db.queryForObject("SELECT status FROM agent_run WHERE run_id=?",String.class,run);
                if(Set.of("COMPLETED","FAILED").contains(status))break;
                Thread.sleep(50);
            }while(System.nanoTime()<deadline);
            assertEquals("COMPLETED",status,"a plan arriving after 11 seconds is still inside the 15-second budget");
            assertEquals("42",db.queryForObject("SELECT output_text FROM agent_run WHERE run_id=?",String.class,run));
        }
    }
    @Test void planningBudgetStillCancelsAnUnresponsiveUpstream()throws Exception {
        int before=planningCancelled.get();
        try(var peer=new WirePeer(port)) {
            peer.text("budget-timeout-plan");
            String run=peer.await("generation.started").path("run_id").asText();
            peer.await("generation.failed",20);
            long deadline=System.nanoTime()+Duration.ofSeconds(3).toNanos();
            while(planningCancelled.get()==before && System.nanoTime()<deadline)Thread.sleep(20);
            assertTrue(planningCancelled.get()>before,"budget expiry must cancel the HTTP request");
            assertTrue(ledger.calls(peer.credentials.path("session_id").asText(),run).isEmpty());
        }
    }
    @Test void usesChatCompletionsToolsAndStreamsFinalAnswer()throws Exception {
        REQUESTS.clear();try(var peer=new WirePeer(port)) {
            peer.text("calculate");String run=peer.await("generation.started").path("run_id").asText();assertEquals("42",peer.await("text.final").path("text").asText());peer.await("generation.completed");
            assertEquals(3,REQUESTS.size());assertFalse(REQUESTS.get(0).path("stream").asBoolean());assertFalse(REQUESTS.get(0).path("parallel_tool_calls").asBoolean());assertEquals("math_calculate",REQUESTS.get(0).path("tools").get(0).path("function").path("name").asText());
            assertTrue(REQUESTS.stream().allMatch(r->r.path("max_completion_tokens").asInt()==2048));
            assertEquals(3,db.queryForObject("SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",Integer.class,run));
            assertEquals(100,db.queryForObject("SELECT SUM(actual_input_tokens) FROM agent_model_usage WHERE run_id=?",Integer.class,run));
            var last=REQUESTS.getLast();assertTrue(last.path("stream_options").path("include_usage").asBoolean());assertTrue(last.path("stream").asBoolean());assertFalse(last.has("tools"));
            assertTrue(java.util.stream.StreamSupport.stream(last.path("messages").spliterator(),false).anyMatch(m->m.path("role").asText().equals("tool") && m.path("tool_call_id").asText().equals("call_calc") && m.path("content").asText().contains("42")));
            assertEquals("COMPLETED",ledger.calls(peer.credentials.path("session_id").asText(),run).getFirst().get("status"));
        }
    }
    @Test void rejectsTruncatedPlanningBeforeAnyToolExecutes()throws Exception {
        try(var peer=new WirePeer(port)){peer.text("incomplete-plan");String run=peer.await("generation.started").path("run_id").asText();peer.await("generation.failed");assertTrue(ledger.calls(peer.credentials.path("session_id").asText(),run).isEmpty());}
    }
}
