package org.streamagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.streamagent.context.*;
import org.streamagent.deployment.DeploymentSettings;
import org.streamagent.durable.*;
import org.streamagent.model.*;
import org.streamagent.observability.ExecutionTelemetry;
import org.streamagent.output.AudioStorage;
import org.streamagent.proto.ServerEvent;
import org.streamagent.tools.*;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class WorkerCancellationIntegrationTest {
    enum Stage { PLANNING, ASR }

    @ParameterizedTest @EnumSource(Stage.class)
    void cancelsEarlyHttpRequestAndReleasesOnlyWorkerSlot(Stage stage)throws Exception {
        var requested=new CountDownLatch(1);var upstreamCancelled=new CountDownLatch(1);
        var json=new ObjectMapper();
        var upstream=HttpServer.create().host("127.0.0.1").port(0).route(routes->{
            routes.post("/v1/audio/transcriptions",(request,response)->request.receive().aggregate().then(response.header("Content-Type","application/json")
                .sendString(Mono.<String>never().doOnSubscribe(ignored->requested.countDown()).doOnCancel(upstreamCancelled::countDown)).then()));
            routes.post("/v1/chat/completions",(request,response)->request.receive().aggregate().asString().flatMapMany(body->{
                try {
                    var value=json.readTree(body);
                    if(value.path("stream").asBoolean())return response.header("Content-Type","text/event-stream").sendString(Mono.just("data: {\"choices\":[{\"delta\":{\"content\":\"next answer\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
                    String query="";for(var message:value.path("messages"))if(message.path("role").asText().equals("user"))query=message.path("content").asText();
                    Mono<String> reply=query.equals("slow")?Mono.<String>never().doOnSubscribe(ignored->requested.countDown()).doOnCancel(upstreamCancelled::countDown)
                        :Mono.just("{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"stop\"}]}");
                    return response.header("Content-Type","application/json").sendString(reply);
                }catch(Exception ex){return response.status(500).send();}
            }));
        }).bindNow();
        var meters=new SimpleMeterRegistry();
        try(var f=new DurableStoreTest.Fixture("h2")) {
            var telemetry=new ExecutionTelemetry(Tracer.NOOP,meters);
            var modelSettings=new ModelSettings();modelSettings.setChatModel("fixture");modelSettings.setAsrModel("fixture");modelSettings.setBaseUrl("http://127.0.0.1:"+upstream.port()+"/v1");
            var models=new CompatibleModels(modelSettings,json);var budgets=new ModelBudget(f.db,f.store,modelSettings);
            var memory=new MemoryService(f.db,f.store,new DeploymentSettings("all"));var knowledge=new KnowledgeService(f.db,f.store,json);
            var context=new ContextService(knowledge,memory,f.store,f.db,telemetry,false,false,16000,json);
            var settings=new ToolSettings(stage==Stage.PLANNING,false,List.of("clock_now"),8,3,20000,8000,24000,"");
            var registry=new ToolRegistry(settings,f.store,knowledge,memory,json);
            var engine=new ToolEngine(new ToolLedger(f.db,f.store),f.store,settings,telemetry);
            var tools=new AgentTools(models,registry,engine,settings,f.store,telemetry,null,null);
            AudioStorage audio=new AudioStorage(){public ServerEvent externalize(ServerEvent event){return event;}public ServerEvent hydrate(ServerEvent event){return event;}};
            var worker=new RunWorker(f.store,models,audio,10000,telemetry,"cancel-fixture",0,1,context,tools,budgets);
            try {
                worker.start();var binding=DurableStoreTest.bind(f.store);
                var command=stage==Stage.ASR?new DurableStore.Command(UUID.randomUUID().toString(),1,"audio.end","","",new byte[]{0,0}):DurableStoreTest.command(1,"slow");
                String first=f.store.accept(binding,command).runId();worker.poll();assertTrue(requested.await(5,TimeUnit.SECONDS),"early model request must reach the HTTP server");
                f.store.accept(binding,new DurableStore.Command(UUID.randomUUID().toString(),2,"interrupt","",first,null));worker.reconcile();
                String next=f.store.accept(binding,DurableStoreTest.command(3,"next")).runId();
                assertTrue(upstreamCancelled.await(3,TimeUnit.SECONDS),"cancellation must close the actual upstream HTTP subscription");
                long deadline=System.nanoTime()+Duration.ofSeconds(3).toNanos();
                while(!f.store.run(next).status().equals("COMPLETED") && System.nanoTime()<deadline){worker.poll();Thread.sleep(20);}
                assertEquals("CANCELLED",f.store.run(first).status());assertEquals("COMPLETED",f.store.run(next).status(),"cancelled work must release max-active=1 without waiting for its model timeout");
                assertEquals("next answer",f.store.run(next).output());
                assertFalse(f.store.events(binding.sessionId(),0,100).stream().anyMatch(event->event.getGenerationId().equals(first) && Set.of("transcript.final","text.delta","text.final","generation.completed","generation.failed").contains(event.getType())),"cancelled request must not commit late output");
            }finally{worker.close();}
        }finally{upstream.disposeNow();meters.close();}
    }
}
