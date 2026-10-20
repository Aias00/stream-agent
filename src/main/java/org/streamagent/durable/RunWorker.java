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

@Component
@EnableScheduling
public class RunWorker {
    private final DurableStore store;
    private final Models models;
    private final org.streamagent.output.AudioStorage blobs;
    private final long lease;
    private final String owner = UUID.randomUUID().toString();
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, Work> running = new ConcurrentHashMap<>();
    private volatile boolean closed;
    private static final class Work {
        final DurableStore.Run run;
        final Queue<String[]> steps=new ConcurrentLinkedQueue<>();
        volatile boolean cancelled;
        volatile Stream<ServerEvent> stream;
        volatile FutureTask<Void> task;
        Work(DurableStore.Run run) { this.run=run; }
        void cancel() {
            // Interrupting a thread inside H2 FileChannel I/O can close the shared database channel.
            // Fence writes in the store and cancel the upstream stream without interrupting JDBC.
            cancelled=true;var s=stream;if(s!=null)s.close();
        }
    }
    public RunWorker(DurableStore store, Models models, org.streamagent.output.AudioStorage blobs, @Value("${agent.worker.lease-ms:10000}") long lease) {
        this.store=store;this.models=models;this.blobs=blobs;this.lease=lease;
    }
    @Scheduled(fixedDelayString="${agent.worker.poll-ms:100}")
    public void poll() {
        if(closed)return;
        store.recoverExpired();
        reconcile();
        for(String id:store.candidates()) {
            if(running.size()>=16)break;
            var run=store.claim(id,owner,lease);if(run==null)continue;
            var work=new Work(run);
            work.task=new FutureTask<>(()-> { execute(work); return null; }) {
                @Override protected void done() { running.remove(run.id(),work); }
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
        try {
            if(work.cancelled || closed)return;
            String text=run.text();
            if(text.isEmpty()) {
                store.step(run,"ASR","RUNNING");
                text=models.transcribe(run.audio()).block(Duration.ofSeconds(25));
                if(text==null || text.isBlank())throw new IllegalStateException("empty transcription");
                store.transcript(run,text);store.step(run,"ASR","COMPLETED");
            }
            if(work.cancelled || closed || !store.active(run))return;
            var messages=new ArrayList<>(store.history(run.sessionId()));messages.add(new Models.Message("user",text));
            store.step(run,"LLM","RUNNING");
            var output=new ModelPipeline(models).output(messages,(step,state)->work.steps.add(new String[]{step,state}))
                .timeout(Duration.ofSeconds(60))
                .takeUntilOther(reactor.core.publisher.Mono.delay(Duration.ofSeconds(90)).flatMap(t->reactor.core.publisher.Mono.error(new IllegalStateException("generation deadline"))));
            StringBuilder answer=new StringBuilder();
            try(Stream<ServerEvent> stream=output.toStream(1)) {
                work.stream=stream;
                if(work.cancelled || closed)return;
                var iterator=stream.iterator();
                while(iterator.hasNext()) {
                    ServerEvent event=iterator.next();
                    flushSteps(work);
                    if(work.cancelled || closed || Thread.currentThread().isInterrupted() || !store.active(run))return;
                    if(event.getType().equals("text.delta"))answer.append(event.getText());
                    if(!event.getAudio().isEmpty())Thread.sleep(Math.max(1,event.getAudio().size()*1000L/48000));
                    if(work.cancelled || closed || !store.active(run))return;
                    if(!store.output(run,blobs.externalize(event)))return;
                }
            }
            flushSteps(work);
            if(answer.isEmpty())throw new IllegalStateException("empty answer");
            store.complete(run,answer.toString());
        }catch(Exception ex) {
            if(!closed && !work.cancelled && !Thread.currentThread().isInterrupted())store.fail(run,"Model request failed or timed out; verify endpoint, model names and credentials.");
        }finally { running.remove(run.id(),work); }
    }
    private void flushSteps(Work work) {
        // Reactor cancellation may interrupt scheduler threads. Keep all JDBC on the cooperative worker.
        String[] step;while(!closed && !work.cancelled && (step=work.steps.poll())!=null)store.step(work.run,step[0],step[1]);
    }
    @PreDestroy public void close() {
        closed=true;running.values().forEach(Work::cancel);threads.shutdown();
        // Leave RUNNING rows intact. Lease expiry enables recovery after a crash or restart.
    }
}
