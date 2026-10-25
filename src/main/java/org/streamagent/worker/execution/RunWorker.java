package org.streamagent.worker.execution;

import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.model.ModelPipeline;
import org.streamagent.domain.model.Models;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.*;
import org.springframework.stereotype.Component;
import org.streamagent.proto.ServerEvent;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;
import static org.streamagent.infrastructure.observability.WorkerObservations.measure;
import static org.streamagent.infrastructure.observability.WorkerObservations.Stage.*;

@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
public class RunWorker implements org.springframework.context.SmartLifecycle {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(RunWorker.class);
    private final ModelBudget modelBudget;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.streamagent.infrastructure.observability.WorkerObservations observations;
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private org.streamagent.infrastructure.output.RedisOutputNotifications notifications;
    private final DurableStore store;
    private final Models models;
    private final org.streamagent.infrastructure.output.AudioStorage blobs;
    private final org.streamagent.domain.context.ContextService context;
    private final org.streamagent.worker.tools.AgentTools agentTools;
    private final long lease;
    private final org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry;
    private final String owner;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService renewalTimer=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("worker-renew-timer-",0).factory());
    private volatile ThreadPoolExecutor renewalThreads;
    @Value("${agent.worker.renew-concurrency:4}") private int renewConcurrency=4;
    @Value("${agent.worker.renew-ms:2000}") private long renewMs=2000;
    private final Map<String, Work> running = new ConcurrentHashMap<>();
    private volatile boolean closed,draining,started;
    private final Object lifecycle=new Object();
    private final java.util.concurrent.atomic.AtomicBoolean polling=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean recovering=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean stopping=new java.util.concurrent.atomic.AtomicBoolean();
    private final long drainMs;
    private final int maxActive;
    private static final class Work {
        final DurableStore.Run run;
        final long dispatchedAt=System.nanoTime();
        final java.util.concurrent.atomic.AtomicBoolean renewing=new java.util.concurrent.atomic.AtomicBoolean();
        volatile long lastRenewed=dispatchedAt;
        final Map<String,org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope> spans=new HashMap<>();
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
    public RunWorker(DurableStore store, Models models, org.streamagent.infrastructure.output.AudioStorage blobs, @Value("${agent.worker.lease-ms:10000}") long lease, org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry,@Value("${agent.worker.id:}")String workerId,@Value("${agent.worker.drain-ms:10000}")long drainMs,@Value("${agent.worker.max-active:16}")int maxActive,org.streamagent.domain.context.ContextService context,org.streamagent.worker.tools.AgentTools agentTools,ModelBudget modelBudget) {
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
    public void poll() {
        if(closed || draining || !started || !polling.compareAndSet(false,true))return;
        try {
            if(closed || draining)return;
            if(notifications!=null && !notifications.available())return;
            reconcile();
            if(closed || draining)return;
            for(String id:store.candidates()) {
                if(closed || draining)return;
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
                            LOG.warn("Worker task escaped execution boundary run_id={} error_detail={}",run.id(),org.streamagent.infrastructure.observability.FailureDiagnostics.describe(failure.getCause()));
                        }
                        catch(CancellationException ignored){}
                        catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                    }
                };
                synchronized(lifecycle) {
                    if(closed || draining) {
                        telemetry.event("worker.claim","abandoned");
                        // The claim already committed. Do not start a model; leave fenced lease recovery to the store.
                        return;
                    }
                    running.put(id,work);threads.execute(work.task);
                }
            }
        }finally{polling.set(false);}
    }
    public void renew() {
        var executor=renewalThreads;if(closed || executor==null)return;
        var ordered=new ArrayList<>(running.values());
        ordered.sort(Comparator.comparingLong(work->work.lastRenewed));
        for(var work:ordered) {
            if(closed)return;
            if(!work.renewing.compareAndSet(false,true))continue;
            try{executor.execute(()->{
                try {
                    if(closed || running.get(work.run.id())!=work)return;
                    if(!store.renew(work.run,lease))cancel(work);else work.lastRenewed=System.nanoTime();
                }catch(RuntimeException failure){report("worker.renew",work.run,failure);}
                finally{work.renewing.set(false);}
            });}catch(RejectedExecutionException full){work.renewing.set(false);}
        }
    }
    @Scheduled(fixedDelayString="${agent.worker.recovery-ms:1000}")
    public void recover() {
        if(closed || draining || !started || !recovering.compareAndSet(false,true))return;
        org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope scan=null;
        try {
            scan=telemetry.open("worker.recovery.scan","",Map.of());
            int recovered=store.recoverExpired(recoveryBatch,recoveryBudgetMs,recoveryMaxRestarts);
            if(scan!=null)scan.tag("recovery.processed",String.valueOf(recovered));
        }catch(RuntimeException failure){
            if(scan!=null)scan.error("recovery_failed",failure);
            throw failure;
        }
        finally {
            try{if(scan!=null)scan.close();}finally{recovering.set(false);}
        }
    }
    @Value("${agent.worker.recovery.max-restarts:2}") private int recoveryMaxRestarts=2;
    @Value("${agent.worker.recovery-batch:32}") private int recoveryBatch=32;
    @Value("${agent.worker.recovery-budget-ms:250}") private long recoveryBudgetMs=250;
    @jakarta.annotation.PostConstruct void validateRecovery() {
        if(recoveryBatch<1 || recoveryBatch>256 || recoveryBudgetMs<1 || recoveryBudgetMs>5000 || recoveryMaxRestarts<0 || recoveryMaxRestarts>10)
            throw new IllegalArgumentException("invalid worker recovery limits");
    }
    public void reconcile() {
        for(var work:running.values()) {
            if(closed || draining)return;
            try{if(!store.active(work.run))cancel(work);}
            catch(RuntimeException failure){report("worker.reconcile",work.run,failure);}
        }
    }
    private void cancel(Work work) {
        try{work.cancel();}catch(RuntimeException failure){report("worker.cancel",work.run,failure);}
    }
    private void report(String operation,DurableStore.Run run,Throwable failure) {
        LOG.warn("operation={} run_id={} error_detail={}",operation,run.id(),org.streamagent.infrastructure.observability.FailureDiagnostics.describe(failure));
        try{telemetry.event(operation,"error");}catch(RuntimeException ignored){}
    }
    private void execute(Work work) {
        var run=work.run;
        org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope execution=null;
        try {
            if(observations!=null)observations.record(DISPATCH,System.nanoTime()-work.dispatchedAt);
            execution=telemetry.open("agent.run",measure(observations,TRACE_CONTEXT,()->store.traceParent(run.id())),Map.of("run.id",run.id(),"session.id",run.sessionId(),"execution.epoch",String.valueOf(run.epoch()),"langfuse.observation.type","agent"));
            work.traceParent=execution.parent();
            executeBody(work,execution);
        }catch(Exception ex) {
            if(!closed && !work.cancelled && !(ex instanceof CancellationException))report("worker.execution",run,ex);
            if(execution!=null)try {
                if(closed || work.cancelled || ex instanceof CancellationException)execution.cancelled();else execution.error("execution_failed",ex);
            }catch(RuntimeException observationFailure){report("worker.telemetry",run,observationFailure);}
            if(!closed && !work.cancelled && !Thread.currentThread().isInterrupted())try {
                store.fail(run,ex instanceof org.streamagent.domain.security.TenantGovernance.Limited?"Tenant token quota exceeded; inspect tenant usage and limits.":ex instanceof ModelBudget.Exceeded?"Token budget exceeded; reduce context or adjust model token limits.":ex instanceof org.streamagent.domain.context.ContextBudget.Exceeded?"Context budget exceeded; shorten the input or increase the configured context limit.":ex instanceof org.streamagent.infrastructure.persistence.ToolLedger.UncertainOutcome?"A tool outcome is uncertain. Check tool history before retrying to avoid duplicate external effects.":"Model or tool execution failed or timed out; inspect task history and configuration.");
            }catch(RuntimeException persistenceFailure){report("worker.failure_persistence",run,persistenceFailure);}
        }finally {
            for(var stage:work.spans.values())closeScope(work,stage,true);
            work.spans.clear();
            if(execution!=null)closeScope(work,execution,closed || work.cancelled);
            running.remove(run.id(),work);
        }
    }
    private void closeScope(Work work,org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope scope,boolean cancelled) {
        try{if(cancelled)scope.cancelled();}catch(RuntimeException failure){report("worker.telemetry",work.run,failure);}
        finally{try{scope.close();}catch(RuntimeException failure){report("worker.telemetry",work.run,failure);}}
    }
    private void executeBody(Work work,org.streamagent.infrastructure.observability.ExecutionTelemetry.Scope execution) {
        var run=work.run;
        try(var budget=measure(observations,POLICY,()->modelBudget.open(run))) {
            var agentPolicy=org.streamagent.domain.admin.AgentConfiguration.current();
            if(agentPolicy!=null){execution.tag("agent.id",agentPolicy.id());execution.tag("agent.revision",String.valueOf(agentPolicy.revision()));}
            if(work.cancelled || closed)return;
            String text=run.text();
            if(text.isEmpty()) {
                store.step(run,"ASR","RUNNING");
                try(var asr=telemetry.detached("agent.stage.asr",execution.parent(),Map.of("run.id",run.id(),"session.id",run.sessionId()))) {
                    try{text=work.cancellation.await(()->models.transcribe(run.audio()).contextWrite(c->c.put(org.streamagent.worker.model.ModelObservations.Context.class,org.streamagent.worker.model.ModelObservations.context(run,execution.parent()))),Duration.ofSeconds(25));}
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
                        .flatMap(t->reactor.core.publisher.Mono.error(new IllegalStateException("generation deadline"))))
                    .contextWrite(c->c.put(org.streamagent.worker.model.ModelObservations.Context.class,org.streamagent.worker.model.ModelObservations.context(run,execution.parent())));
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
            budget.finish();
            measure(observations,COMPLETE,()->{store.complete(run,answer.toString());return null;});
        }catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new CancellationException("worker interrupted");}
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
    @Override public void start(){
        synchronized(lifecycle) {
            if(started || closed || draining)return;
            if(renewConcurrency<1 || renewConcurrency>32 || renewMs<10 || renewMs>=lease)throw new IllegalArgumentException("invalid worker renewal limits");
            renewalThreads=new ThreadPoolExecutor(renewConcurrency,renewConcurrency,0,TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(maxActive),Thread.ofVirtual().name("worker-renew-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
            started=true;
            threads.execute(()->{try{recover();}catch(RuntimeException failure){LOG.warn("Worker startup recovery failed; scheduled scan will retry error_detail={}",org.streamagent.infrastructure.observability.FailureDiagnostics.describe(failure));}});
            renewalTimer.scheduleWithFixedDelay(()->{try{renew();}catch(RuntimeException failure){LOG.warn("Worker renewal dispatch failed error_detail={}",org.streamagent.infrastructure.observability.FailureDiagnostics.describe(failure));}},renewMs,renewMs,TimeUnit.MILLISECONDS);
        }
    }
    @Override public boolean isRunning(){return started && !closed;}
    @Override public int getPhase(){return Integer.MAX_VALUE;}
    @Override public void stop(){close();}
    @Override public void stop(Runnable callback){try{close();}finally{callback.run();}}
    @PreDestroy public void close() {
        long end=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(drainMs),renewAt=0;
        if(!stopping.compareAndSet(false,true))return;
        synchronized(lifecycle){draining=true;}
        if(closed)return;
        try {
            while((!running.isEmpty() || polling.get()) && System.nanoTime()<end) {
                if(System.nanoTime()>=renewAt){renew();renewAt=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(Math.max(100,lease/3));}
                try{Thread.sleep(100);}catch(InterruptedException ex){Thread.currentThread().interrupt();break;}
            }
        }finally {
            synchronized(lifecycle){closed=true;}
            renewalTimer.shutdown();
            var renewals=renewalThreads;if(renewals!=null){renewals.getQueue().clear();renewals.shutdown();}
            try{running.values().forEach(this::cancel);}finally{threads.shutdown();}
            try{threads.awaitTermination(2,TimeUnit.SECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}
        }
        // Leave RUNNING rows intact. Lease expiry enables recovery after a crash or restart.
    }
}
