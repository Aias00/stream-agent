package org.streamagent.durable;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.streamagent.model.*;
import org.streamagent.proto.ServerEvent;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;
import static org.streamagent.observability.WorkerObservations.measure;
import static org.streamagent.observability.WorkerObservations.Stage.*;

@Component
@org.streamagent.deployment.EnabledRole("worker")
public class RunWorker implements org.springframework.context.SmartLifecycle {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RunWorker.class);
    private final ModelBudget modelBudget;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.observability.WorkerObservations observations;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.streamagent.output.RedisOutputNotifications notifications;
    private final DurableStore store;
    private final Models models;
    private final org.streamagent.output.AudioStorage blobs;
    private final org.streamagent.context.ContextService context;
    private final org.streamagent.tools.AgentTools agentTools;
    private final long lease;
    private final org.streamagent.observability.ExecutionTelemetry telemetry;
    private final String owner;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Work> running = new ConcurrentHashMap<>();
    private volatile boolean closed,draining,started;
    private final long drainMs;
    private final int maxActive;
    private static final class Work {
        final DurableStore.Run run;
        final long dispatchedAt=System.nanoTime();
        final Map<String,org.streamagent.observability.ExecutionTelemetry.Scope> spans=new HashMap<>();
        String traceParent;
        final Queue<String[]> steps=new ConcurrentLinkedQueue<>();
        final ExecutionCancellation cancellation=new ExecutionCancellation();
        volatile boolean cancelled;
        volatile Stream<ServerEvent> stream;
        volatile FutureTask<Void> task;
        Work(DurableStore.Run run) { this.run=run; }
        void cancel() {
            // Interrupting a thread inside H2 FileChannel I/O can close the shared database channel.
            // Fence writes in the store and cancel the upstream stream without interrupting JDBC.
            cancelled=true;cancellation.cancel();var s=stream;if(s!=null)s.close();
        }
    }
    public RunWorker(DurableStore store, Models models, org.streamagent.output.AudioStorage blobs, @Value("${agent.worker.lease-ms:10000}") long lease, org.streamagent.observability.ExecutionTelemetry telemetry,@Value("${agent.worker.id:}")String workerId,@Value("${agent.worker.drain-ms:10000}")long drainMs,@Value("${agent.worker.max-active:16}")int maxActive,org.streamagent.context.ContextService context,org.streamagent.tools.AgentTools agentTools,ModelBudget modelBudget) {
        this.modelBudget=modelBudget;
        this.agentTools=agentTools;
        this.context=context;
        if(drainMs<0 || drainMs>90000 || maxActive<1 || maxActive>256)throw new IllegalArgumentException("invalid worker drain or concurrency limits");
        this.drainMs=drainMs;this.maxActive=maxActive;
        this.owner=workerId.isBlank()?UUID.randomUUID().toString():workerId;
        if(!owner.matches("[A-Za-z0-9_-]{1,36}"))throw new IllegalArgumentException("invalid agent.worker.id");
        this.store=store;this.models=models;this.blobs=blobs;this.lease=lease;this.telemetry=telemetry;
        telemetry.gauge("agent.worker.active",v->running.size(),this);
    }
    @Scheduled(fixedDelayString="${agent.worker.poll-ms:100}")
    public synchronized void poll() {
        if(closed || draining || !started)return;
        if(notifications!=null && !notifications.available())return;
        store.recoverExpired();
        reconcile();
        for(String id:store.candidates()) {
            if(notifications!=null && !notifications.available())break;
            if(running.size()>=maxActive)break;
            var run=measure(observations,CLAIM,()->store.claim(id,owner,lease));if(run==null)continue;
            var work=new Work(run);
            work.task=new FutureTask<>(()-> { execute(work); return null; }) {
                @Override protected void done() {
                    running.remove(run.id(),work);
                    try{get();}
                    catch(ExecutionException failure){
                        telemetry.event("worker.dispatch","error");
                        LOG.warn("Worker task escaped execution boundary run_id={} error_detail={}",run.id(),org.streamagent.observability.FailureDiagnostics.describe(failure.getCause()));
                    }
                    catch(CancellationException ignored){}
                    catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                }
            };
            running.put(id,work); threads.execute(work.task);
        }
    }
    @Scheduled(fixedDelayString="${agent.worker.renew-ms:2000}")
    public void renew() {
        for(var work:running.values()) if(!store.renew(work.run,lease))work.cancel();
    }
    public void reconcile() { for(var work:running.values())if(!store.active(work.run))work.cancel(); }
    private void execute(Work work) {
        var run=work.run;
        if(observations!=null)observations.record(DISPATCH,System.nanoTime()-work.dispatchedAt);
        var execution=telemetry.open("agent.run",measure(observations,TRACE_CONTEXT,()->store.traceParent(run.id())),Map.of("run.id",run.id(),"session.id",run.sessionId(),"execution.epoch",String.valueOf(run.epoch())));
        work.traceParent=execution.parent();
        try(var budget=measure(observations,POLICY,()->modelBudget.open(run))) {
            if(work.cancelled || closed)return;
            String text=run.text();
            if(text.isEmpty()) {
                store.step(run,"ASR","RUNNING");
                try(var asr=telemetry.detached("agent.stage.asr",execution.parent(),Map.of("run.id",run.id(),"session.id",run.sessionId()))) {
                    try{text=work.cancellation.await(()->models.transcribe(run.audio()),Duration.ofSeconds(25));}
                    catch(RuntimeException ex){if(work.cancellation.getAsBoolean())asr.cancelled();else asr.error("model_failed");throw ex;}
                }
                if(text==null || text.isBlank())throw new IllegalStateException("empty transcription");
                store.transcript(run,text);store.step(run,"ASR","COMPLETED");
            }
            if(work.cancelled || closed || !store.active(run))return;
            long generationStarted=System.nanoTime();
            String preparedText=text;
            var messages=measure(observations,CONTEXT,()->context.prepare(run,preparedText,execution.parent()));
            var conversation=agentTools.open(run,messages,execution.parent(),work.cancellation);
            var pipeline=new ModelPipeline(models);
            StringBuilder answer=new StringBuilder();
            boolean more;
            do {
                if(work.cancelled || closed || !store.active(run))return;
                long remaining=TimeUnit.SECONDS.toNanos(90)-(System.nanoTime()-generationStarted);
                if(remaining<=0)throw new IllegalStateException("generation deadline");
                var calls=new java.util.concurrent.atomic.AtomicReference<List<Models.ToolCall>>();
                var turnOutput=conversation.next().<String>handle((chunk,sink)->{
                    if(!chunk.calls().isEmpty()) {
                        if(!calls.compareAndSet(null,List.copyOf(chunk.calls())))throw new IllegalStateException("duplicate tool-call completion");
                    }
                    if(!chunk.content().isEmpty())sink.next(chunk.content());
                });
                store.step(run,"LLM","RUNNING");
                work.steps.add(new String[]{"LLM","RUNNING",String.valueOf(System.currentTimeMillis())});
                var output=work.cancellation.guard(OutputBatching.apply(pipeline.output(turnOutput,(step,state)->work.steps.add(new String[]{step,state,String.valueOf(System.currentTimeMillis())})),outcome->telemetry.event("worker.text_fragment",outcome)))
                    .timeout(Duration.ofSeconds(60))
                    .takeUntilOther(reactor.core.publisher.Mono.delay(Duration.ofNanos(Math.max(1,TimeUnit.SECONDS.toNanos(90)-(System.nanoTime()-generationStarted))))
                        .flatMap(t->reactor.core.publisher.Mono.error(new IllegalStateException("generation deadline"))));
                var turnText=new StringBuilder();
                try(Stream<ServerEvent> stream=output.toStream(1)) {
                    work.stream=stream;
                    if(work.cancelled || closed)return;
                    var iterator=stream.iterator();
                    while(iterator.hasNext()) {
                        ServerEvent event=iterator.next();
                        flushSteps(work);
                        if(work.cancelled || closed || Thread.currentThread().isInterrupted() || !store.active(run))return;
                        if(event.getType().equals("text.delta")){answer.append(event.getText());turnText.append(event.getText());}
                        if(!event.getAudio().isEmpty())Thread.sleep(Math.max(1,event.getAudio().size()*1000L/48000));
                        if(work.cancelled || closed || !store.active(run))return;
                        if(!measure(observations,OUTPUT,()->store.output(run,blobs.externalize(event))))return;
                        if(event.getType().equals("text.delta"))telemetry.event("worker.text_fragment","persisted");
                    }
                }
                flushSteps(work);
                more=conversation.continueWith(turnText.toString(),calls.get()==null?List.of():calls.get());
            }while(more);
            if(answer.isEmpty())throw new IllegalStateException("empty answer");
            budget.flush();
            measure(observations,COMPLETE,()->{store.complete(run,answer.toString());return null;});
        }catch(Exception ex) {
            if(closed || work.cancelled || ex instanceof CancellationException)execution.cancelled();else execution.error("execution_failed",ex);
            if(!closed && !work.cancelled && !Thread.currentThread().isInterrupted())store.fail(run,ex instanceof org.streamagent.security.TenantGovernance.Limited?"Tenant token quota exceeded; inspect tenant usage and limits.":ex instanceof ModelBudget.Exceeded?"Token budget exceeded; reduce context or adjust model token limits.":ex instanceof org.streamagent.context.ContextBudget.Exceeded?"Context budget exceeded; shorten the input or increase the configured context limit.":ex instanceof org.streamagent.tools.ToolEngine.UncertainOutcome?"A tool outcome is uncertain. Check tool history before retrying to avoid duplicate external effects.":"Model or tool execution failed or timed out; inspect task history and configuration.");
        }finally {
            if(closed || work.cancelled)execution.cancelled();
            for(var stage:work.spans.values()){stage.cancelled();stage.close();}
            work.spans.clear();execution.close();running.remove(run.id(),work);
        }
    }
    private void flushSteps(Work work) {
        // Reactor cancellation may interrupt scheduler threads. Keep all JDBC on the cooperative worker.
        String[] step;while(!closed && !work.cancelled && (step=work.steps.poll())!=null) {
            String key=step[0];
            if(step[1].equals("RUNNING")) {
                var previous=work.spans.remove(key);if(previous!=null){previous.cancelled();previous.close();}
                work.spans.put(key,telemetry.detachedAt("agent.stage."+key.toLowerCase(Locale.ROOT),work.traceParent,Map.of("run.id",work.run.id(),"session.id",work.run.sessionId()),Long.parseLong(step[2])));
            }else {var stage=work.spans.remove(key);if(stage!=null)stage.close();}
            store.step(work.run,key,step[1]);
        }
    }
    @Override public void start(){started=true;}
    @Override public boolean isRunning(){return started && !closed;}
    @Override public int getPhase(){return Integer.MAX_VALUE;}
    @Override public void stop(){close();}
    @Override public void stop(Runnable callback){try{close();}finally{callback.run();}}
    @PreDestroy public synchronized void close() {
        if(closed)return;
        draining=true;
        long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(drainMs),renewAt=0;
        while(!running.isEmpty() && System.nanoTime()<end) {
            if(System.nanoTime()>=renewAt){renew();renewAt=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.max(100,lease/3));}
            try{Thread.sleep(100);}catch(InterruptedException ex){Thread.currentThread().interrupt();break;}
        }
        closed=true;running.values().forEach(Work::cancel);threads.shutdown();
        try{threads.awaitTermination(2,TimeUnit.SECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}
        // Leave RUNNING rows intact. Lease expiry enables recovery after a crash or restart.
    }
}
