package org.streamagent;

import io.grpc.Status;
import io.grpc.stub.*;
import org.streamagent.durable.*;
import org.streamagent.proto.*;
import java.io.ByteArrayOutputStream;
import java.util.*;
import java.util.concurrent.*;

/** RPC owns a connection, not task execution. Durable events are always read in DB order. */
public class SessionRuntime extends SessionServiceGrpc.SessionServiceImplBase implements AutoCloseable {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(SessionRuntime.class);
    private final DurableStore store;
    private final org.streamagent.output.OutputLog log;
    private final org.streamagent.output.AudioStorage blobs;
    private final TransportSettings settings;
    private final org.streamagent.observability.ExecutionTelemetry telemetry;
    private final org.streamagent.security.SessionSecurity security;
    private final Semaphore connections;
    private final ConnectionReleases releases;
    private final ScheduledThreadPoolExecutor timer=new ScheduledThreadPoolExecutor(2,Thread.ofPlatform().name("runtime-timer-",0).factory());
    private final ThreadFactory connectionThreads=Thread.ofVirtual().name("runtime-connection-",0).factory();
    private final java.util.Set<Connection> attached=ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String,java.util.Set<Connection>> sessions=new ConcurrentHashMap<>();
    private final AutoCloseable outputSubscription;
    private final java.util.concurrent.atomic.AtomicBoolean outputWakeScheduled=new java.util.concurrent.atomic.AtomicBoolean();
    private final RuntimeMaintenanceSettings maintenance;
    private final ExecutorService maintenanceThreads=Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("runtime-maintenance-",0).factory());
    private final Semaphore maintenanceSlots;
    private final Semaphore identityChecks;
    private int maintenanceCursor;
    private volatile boolean stopped;
    public SessionRuntime(DurableStore store, org.streamagent.output.OutputLog log, org.streamagent.output.AudioStorage blobs, TransportSettings settings, org.streamagent.observability.ExecutionTelemetry telemetry) {this(store,log,blobs,settings,telemetry,null);}
    public SessionRuntime(DurableStore store, org.streamagent.output.OutputLog log, org.streamagent.output.AudioStorage blobs, TransportSettings settings, org.streamagent.observability.ExecutionTelemetry telemetry,org.streamagent.security.SessionSecurity security) {this(store,log,blobs,settings,telemetry,security,new RuntimeMaintenanceSettings());}
    public SessionRuntime(DurableStore store, org.streamagent.output.OutputLog log, org.streamagent.output.AudioStorage blobs, TransportSettings settings, org.streamagent.observability.ExecutionTelemetry telemetry,org.streamagent.security.SessionSecurity security,RuntimeMaintenanceSettings maintenance) {
        this.telemetry=telemetry;this.store=store;this.log=log;this.blobs=blobs;this.settings=settings;this.security=security;this.connections=new Semaphore(settings.maxConnections());
        outputSubscription=log.subscribe(this::outputAvailable);
        this.maintenance=maintenance;this.maintenanceSlots=new Semaphore(maintenance.concurrency());identityChecks=new Semaphore(maintenance.concurrency());timer.setRemoveOnCancelPolicy(true);
        releases=new ConnectionReleases(store,telemetry,Math.min(settings.maxConnections(),8192),2);
        telemetry.gauge("agent.runtime.connections",v->attached.size(),this);
        telemetry.gauge("agent.runtime.connection.slots.inuse",v->settings.maxConnections()-connections.availablePermits(),this);
        telemetry.gauge("agent.runtime.maintenance.active",v->maintenance.concurrency()-maintenanceSlots.availablePermits(),this);
        telemetry.gauge("agent.runtime.identity.check.active",v->maintenance.concurrency()-identityChecks.availablePermits(),this);
        timer.scheduleWithFixedDelay(this::scheduleMaintenance,maintenance.intervalMs(),maintenance.intervalMs(),TimeUnit.MILLISECONDS);
    }
    private record PendingCheck(Connection connection,DurableStore.Binding binding,boolean renew,long notified){}
    private void outputAvailable(String session,long seq) {
        var local=sessions.get(session);if(local==null || seq<1)return;
        for(var connection:local){connection.notified.incrementAndGet();connection.nextPollAt=0;}
        // One shared wakeup per burst, never one executor task per incoming token.
        if(!stopped && outputWakeScheduled.compareAndSet(false,true))try {
            timer.schedule(()->{outputWakeScheduled.set(false);scheduleMaintenance();},5,TimeUnit.MILLISECONDS);
        }catch(RejectedExecutionException ignored){outputWakeScheduled.set(false);}
    }
    private synchronized void scheduleMaintenance() {
        if(stopped || attached.isEmpty())return;
        var snapshot=attached.toArray(Connection[]::new);int visited=0;
        while(visited<snapshot.length && !stopped) {
            if(!maintenanceSlots.tryAcquire())return;
            var batch=new ArrayList<PendingCheck>();long at=System.nanoTime();
            while(visited<snapshot.length && batch.size()<maintenance.batchSize()) {
                int index=Math.floorMod(maintenanceCursor++,snapshot.length);visited++;var connection=snapshot[index];
                if(connection.closed || at<connection.nextPollAt || !connection.drainPending.compareAndSet(false,true))continue;
                var binding=connection.binding;
                batch.add(new PendingCheck(connection,binding,binding!=null && store.connectionRenewMs()!=Long.MAX_VALUE && at-connection.connectionRenewedAt>=TimeUnit.MILLISECONDS.toNanos(store.connectionRenewMs()),connection.notified.get()));
            }
            if(batch.isEmpty()){maintenanceSlots.release();continue;}
            try{maintenanceThreads.execute(()->maintain(batch));}
            catch(RejectedExecutionException ex){maintenanceSlots.release();batch.forEach(check->check.connection().drainPending.set(false));}
        }
    }
    private void maintain(List<PendingCheck> batch) {
        long observedAt=System.nanoTime();
        try {
            var bindings=batch.stream().map(PendingCheck::binding).filter(Objects::nonNull).toList();
            var renewing=batch.stream().filter(PendingCheck::renew).map(PendingCheck::binding).toList();
            var checkpoints=bindings.isEmpty()?Map.<DurableStore.Binding,DurableStore.ConnectionCheckpoint>of():store.connectionCheckpoints(bindings,renewing);
            if(!bindings.isEmpty())telemetry.event("runtime.connection_checkpoint","success");
            for(var check:batch)check.connection().maintenanceResult(check,check.binding()==null?null:checkpoints.get(check.binding()),observedAt,false);
        }catch(RuntimeException ex){
            telemetry.event("runtime.connection_checkpoint","error");
            for(var check:batch)check.connection().maintenanceResult(check,null,observedAt,true);
        }finally{
            maintenanceSlots.release();
            // Refill a freed slot immediately. Waiting for the next timer tick would cap
            // coverage at concurrency * batchSize / interval (only 5120 sessions/s by default).
            scheduleMaintenance();
        }
    }
    @Override public synchronized StreamObserver<ClientEvent> connect(StreamObserver<ServerEvent> response) {
        var rpc=(ServerCallStreamObserver<ServerEvent>)response;
        try{log.requireDelivery();}catch(org.streamagent.output.RedisOutputNotifications.Unavailable failure){response.onError(Status.UNAVAILABLE.withDescription("realtime delivery unavailable").asRuntimeException());return new StreamObserver<>(){public void onNext(ClientEvent event){}public void onError(Throwable error){}public void onCompleted(){}};}
        if(stopped || !connections.tryAcquire()) {
            response.onError(Status.RESOURCE_EXHAUSTED.withDescription("connection limit").asRuntimeException());
            return new StreamObserver<>() {public void onNext(ClientEvent e){} public void onError(Throwable t){} public void onCompleted(){}};
        }
        final Connection state;
        try{rpc.disableAutoRequest();state=new Connection(response);}
        catch(RuntimeException | Error failure){connections.release();throw failure;}
        attached.add(state);
        try {
            rpc.setOnCancelHandler(state::close);
            if(!state.closed)rpc.request(1);
        }catch(RuntimeException | Error failure){state.close();throw failure;}
        return new StreamObserver<>() {
            public void onNext(ClientEvent event) {state.submit(event.getSerializedSize(),()-> {try{state.handle(event);}finally{if(!state.closed)rpc.request(1);}});}
            public void onError(Throwable t) {state.close();}
            public void onCompleted() {synchronized(response){if(!state.closed){try{response.onCompleted();}finally{state.close();}}}}
        };
    }
    @Override public synchronized void close(){
        stopped=true;attached.forEach(Connection::close);timer.shutdown();maintenanceThreads.shutdown();releases.close();
        if(outputSubscription!=null)try{outputSubscription.close();}catch(Exception ignored){}
    }
    private final class Connection {
        final StreamObserver<ServerEvent> out;
        final ThreadPoolExecutor loop=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(settings.queueEvents()),connectionThreads) {
                @Override protected void terminated(){connections.release();}
            };
        final java.util.concurrent.atomic.AtomicBoolean drainPending=new java.util.concurrent.atomic.AtomicBoolean();
        final java.util.concurrent.atomic.AtomicLong notified=new java.util.concurrent.atomic.AtomicLong();
        final ByteArrayOutputStream audio=new ByteArrayOutputStream();
        volatile DurableStore.Binding binding;
        org.streamagent.security.SessionSecurity.Identity caller;

        final java.util.ArrayDeque<ServerEvent> pending=new java.util.ArrayDeque<>();
        int pendingBytes;
        boolean outputAuthorizationPending;
        final java.util.concurrent.atomic.AtomicInteger inboundBytes=new java.util.concurrent.atomic.AtomicInteger();
        final long openedAt=System.nanoTime();
        long lastInput=openedAt, ackProgress=lastInput, lastProbeAt=openedAt;
        long rateAt=lastInput;
        double tokens=settings.commandBurst();
        long cursor, received;
        volatile long nextPollAt;
        volatile long connectionRenewedAt=openedAt;
        long checkpointAt,checkpointValidUntil;
        int pollDelayMs=100;
        boolean activeRun;
        boolean overrun, readySent;
        volatile boolean closed;
        Connection(StreamObserver<ServerEvent> out) {
            this.out=out;
        }
        void maintenanceResult(PendingCheck check,DurableStore.ConnectionCheckpoint checkpoint,long observedAt,boolean failed) {
            try{loop.execute(()->{
                try{safe(()->{
                    if(failed){terminate("connection storage unavailable; reconnect to retry");return;}
                    if(check.binding()!=binding){nextPollAt=0;return;}
                    if(binding!=null && checkpoint==null){terminateStale("stale or expired connection");return;}
                    if(check.renew())connectionRenewedAt=observedAt;
                    if(checkpoint!=null && fresh(checkpoint,observedAt)){checkpointAt=observedAt;checkpointValidUntil=checkpoint.validUntil();}
                    // Also pace unbound streams, exhausted ACK windows and blocked consumers.
                    nextPollAt=Math.max(nextPollAt,System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(maintenance.intervalMs()));
                    drain(checkpoint,observedAt);
                    // Preserve a wakeup that arrived while this checkpoint was in flight.
                    if(notified.get()!=check.notified() && cursor-received<32 && pending.isEmpty() && ((ServerCallStreamObserver<ServerEvent>)out).isReady())nextPollAt=0;
                });}finally{drainPending.set(false);}
            });}catch(RejectedExecutionException ex){drainPending.set(false);if(!closed)terminate("connection queue full");}
        }
        void submit(int bytes, Runnable action) {
            if(closed)return;
            if(loop.getQueue().size()>=settings.queueEvents() || inboundBytes.addAndGet(bytes)>settings.queueBytes()) {terminate("connection queue full");return;}
            try{loop.execute(()-> {try{safe(action);}finally{inboundBytes.addAndGet(-bytes);}});}
            catch(RejectedExecutionException ex){inboundBytes.addAndGet(-bytes);if(!closed)terminate("connection queue full");}
        }
        void safe(Runnable action) {
            if(closed)return;
            try{action.run();}
            catch(org.streamagent.security.TenantGovernance.Limited ex){if(binding==null)terminate("tenant connection quota exceeded");else send(ServerEvent.newBuilder().setType("command.nack").setText("tenant_quota_exceeded").build());}
            catch(DurableStore.ProtocolException ex) {
                send(ServerEvent.newBuilder().setType("command.nack").setText(ex.code).setExpectedClientSeq(ex.expected).build());
            }catch(Exception ex){terminate("output storage or payload unavailable; reconnect to retry");}
        }
        void handle(ClientEvent event) throws RuntimeException {
            if(!event.hasHeartbeat()){nextPollAt=0;pollDelayMs=100;}
            lastInput=System.nanoTime();
            if(event.getSerializedSize()>settings.maxFrameBytes()+1024) {terminate("message too large");return;}
            if(event.hasResume()) {
                if(binding!=null)throw new DurableStore.ProtocolException("already_attached",0);
                var r=event.getResume();
                String proof=r.getIdentityToken();
                if(security!=null) {
                    try{caller=security.currentCaller(r.getSessionId(),proof.startsWith("Bearer ")?proof:"Bearer "+proof,"runs:read",true);}
                    catch(DurableStore.ProtocolException failure){if(security.enabled()){terminateIdentity();return;}throw failure;}
                    if(security.enabled())store.refreshIdentity(r.getSessionId(),r.getResumeToken(),r.getClientStreamId(),caller);
                }
                binding=store.attach(r.getSessionId(),r.getResumeToken(),r.getClientStreamId(),r.getLastServerSeq());cursor=r.getLastServerSeq();
                sessions.compute(binding.sessionId(),(id,local)->{if(local==null)local=ConcurrentHashMap.newKeySet();local.add(this);return local;});
                connectionRenewedAt=System.nanoTime();
                activeRun=store.hasActiveRun(binding.sessionId());
                received=cursor;
                if(cursor<binding.floor()) {
                    var snapshot=store.snapshot(binding.sessionId());cursor=((Number)snapshot.get("server_seq")).longValue();
                    send(ServerEvent.newBuilder().setType("recovery.gap").setText("Output retention window expired; restored a snapshot.").setStateJson(store.json(snapshot)).build());
                }
                drain();
                ready();
                return;
            }
            if(binding==null)throw new DurableStore.ProtocolException("resume_required",0);
            // A pong carries no resource data. Use a recent fenced checkpoint only when there is
            // no queued output to flush; resource commands and ACK writes keep their full checks.
            if(event.hasHeartbeat() && event.getHeartbeat().length()<=64 && pending.isEmpty() && ((ServerCallStreamObserver<ServerEvent>)out).isReady()
                && System.nanoTime()-checkpointAt<=TimeUnit.MILLISECONDS.toNanos(maintenance.maxCheckpointAgeMs()) && System.currentTimeMillis()<checkpointValidUntil) {
                send(ServerEvent.newBuilder().setType("heartbeat.pong").setRequestId(event.getHeartbeat()).build());return;
            }
            if(!store.owns(binding) || !callerReadable()){terminateStale("stale connection or current identity expired");return;}
            if(event.hasHeartbeat()) {
                if(event.getHeartbeat().length()>64){terminate("heartbeat ID too long");return;}
                send(ServerEvent.newBuilder().setType("heartbeat.pong").setRequestId(event.getHeartbeat()).build());return;
            }
            if(event.hasEventAck()) {
                long ack=event.getEventAck().getServerSeq();store.acknowledge(binding,ack,cursor);if(ack>received)ackProgress=System.nanoTime();received=Math.max(received,ack);return;
            }
            if(event.hasPlaybackAck()){if(event.getPlaybackAck().getDiscarded())store.discarded(binding,event.getPlaybackAck().getGenerationId());else store.played(binding,event.getPlaybackAck().getGenerationId(),event.getPlaybackAck().getOutputSeq());return;}
            if(event.hasAudioStart()){requireCaller("runs:execute");audio.reset();overrun=false;return;}
            if(event.hasAudio()) {
                requireCaller("runs:execute");
                int count=event.getAudio().size();
                if(count==0 || count>6400 || count%2!=0){send(ServerEvent.newBuilder().setType("error").setText("invalid PCM16 chunk").build());return;}
                if(overrun)return;
                if(audio.size()+count>960000){audio.reset();overrun=true;send(ServerEvent.newBuilder().setType("error").setText("audio.overrun").build());return;}
                audio.writeBytes(event.getAudio().toByteArray());return;
            }
            long at=System.nanoTime();tokens=Math.min(settings.commandBurst(),tokens+(at-rateAt)/1_000_000_000.0*settings.commandsPerSecond());rateAt=at;
            if(event.hasText() || event.hasAudioEnd() || event.hasRetryRun())log.requireDelivery();
            if(tokens<1){terminate("command rate exceeded");return;}tokens--;
            String type=event.hasText()?"text.submit":event.hasInterruptGeneration()?"interrupt":event.hasRetryRun()?"run.retry":"audio.end";
            if(event.hasAudioEnd()&&overrun){overrun=false;audio.reset();throw new DurableStore.ProtocolException("audio_discarded",0);}
            byte[] pcm=event.hasAudioEnd()?audio.toByteArray():null;
            try(var span=telemetry.open("agent.runtime.command",event.getTraceParent(),java.util.Map.of("session.id",binding.sessionId(),"command.type",type))) {
                try {
                var command=new DurableStore.Command(event.getCommandId(),event.getClientSeq(),type,event.getText(),event.hasRetryRun()?event.getRetryRun():event.getInterruptGeneration(),pcm,span.parent());
                DurableStore.Accepted result;
                try {requireCaller(type.equals("interrupt")?"runs:cancel":"runs:execute");result=store.accept(binding,command,caller);}
                catch(org.streamagent.security.TenantGovernance.Limited ex){span.error("command_rejected");reject(command,"tenant_quota_exceeded",0);return;}
                catch(DurableStore.ProtocolException ex){span.error("command_rejected");reject(command,ex.code,ex.expected);return;}
                span.tag("run.id",result.runId());span.tag("duplicate",String.valueOf(result.duplicate()));
                if(event.hasAudioEnd()||event.hasText()){audio.reset();overrun=false;}
                drain();
                send(ServerEvent.newBuilder().setType("command.ack").setCommandId(event.getCommandId()).setGenerationId(result.runId()).setExpectedClientSeq(result.expected()).setText(result.duplicate()?"duplicate":"accepted").build());
            }catch(RuntimeException ex){span.error("command_rejected");throw ex;}
            }
        }
        void requireCaller(String permission){if(security!=null)security.requireCaller(binding.sessionId(),caller,permission,false);}
        boolean callerReadable(){try{requireCaller("runs:read");return true;}catch(DurableStore.ProtocolException ex){return false;}}
        void reject(DurableStore.Command command,String code,long expected) {
            boolean notAccepted=false;
            if(java.util.Set.of("empty_input","input_too_large","run_not_retryable","invalid_command_type","invalid_command","unauthorized","tenant_quota_exceeded","agent_disabled").contains(code)) {
                long confirmed=store.unacceptedSequence(binding,command);
                if(confirmed>0){expected=confirmed;notAccepted=true;}
            }
            send(ServerEvent.newBuilder().setType("command.nack").setCommandId(command.id()).setText(code).setExpectedClientSeq(expected)
                .setStateJson(store.json(java.util.Map.of("not_accepted",notAccepted))).build());
        }
        void drain() {drain(null,0);}
        boolean fresh(DurableStore.ConnectionCheckpoint checkpoint,long observedAt) {
            return checkpoint==null || System.nanoTime()-observedAt<=TimeUnit.MILLISECONDS.toNanos(maintenance.maxCheckpointAgeMs()) && System.currentTimeMillis()<checkpoint.validUntil();
        }
        void drain(DurableStore.ConnectionCheckpoint checkpoint,long observedAt) {
            if(closed)return;
            if(!fresh(checkpoint,observedAt)){nextPollAt=0;return;}
            long at=System.nanoTime();
            if(at-(binding==null?openedAt:lastInput)>TimeUnit.MILLISECONDS.toNanos(binding==null?settings.connectTimeoutMs():settings.heartbeatTimeoutMs())) {terminate("connection idle timeout");return;}
            if(cursor>received && at-ackProgress>TimeUnit.MILLISECONDS.toNanos(settings.ackTimeoutMs())) {terminate("event ACK timeout");return;}
            if(checkpoint==null && binding!=null && store.connectionRenewMs()!=Long.MAX_VALUE && at-connectionRenewedAt>=TimeUnit.MILLISECONDS.toNanos(store.connectionRenewMs())) {
                if(!store.renewConnection(binding)){terminateStale("connection lease expired");return;}
                connectionRenewedAt=at;
            }
            if(checkpoint==null && binding!=null && (!store.owns(binding) || !callerReadable())){terminateStale("stale or expired session or current identity");return;}
            // Background browser timers may be throttled beyond the input timeout.
            if(readySent && at-lastProbeAt>=TimeUnit.MILLISECONDS.toNanos(settings.heartbeatIntervalMs())) {
                lastProbeAt=at;
                send(ServerEvent.newBuilder().setType("heartbeat.ping").setRequestId(java.util.UUID.randomUUID().toString()).build());
            }
            long outputObservedAt=checkpoint==null?System.nanoTime():observedAt;
            synchronized(out){outputAuthorizationPending=false;flush();}
            if(binding==null||!pending.isEmpty())return;
            if(checkpoint==null && !store.owns(binding)){terminateStale("stale connection");return;}
            for(int batch=0;batch<8;batch++) {
                if(!((ServerCallStreamObserver<ServerEvent>)out).isReady())return;
                long available=32-(cursor-received);
                if(available<=0)return;
                List<ServerEvent> events;
                try{events=checkpoint!=null && checkpoint.highWater()<=cursor?List.<ServerEvent>of():checkpoint==null?log.read(binding.sessionId(),cursor,(int)Math.min(32,available)):log.read(binding.sessionId(),cursor,(int)Math.min(32,available),checkpoint.highWater());}
                catch(org.streamagent.output.OutputReadAdmission.Deferred deferred){nextPollAt=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(deferred.retryMs());return;}
                if(events.isEmpty()){
                    boolean signalled=log.notificationsActive();
                    ready();nextPollAt=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(signalled?Math.min(1000,maintenance.maxCheckpointAgeMs()):activeRun?100:pollDelayMs);
                    pollDelayMs=activeRun && !signalled?100:Math.min(1000,pollDelayMs*2);return;
                }
                pollDelayMs=100;nextPollAt=0;
                for(var event:events) {
                    if(!((ServerCallStreamObserver<ServerEvent>)out).isReady() || !pending.isEmpty())return;
                    if(event.getServerSeq()!=cursor+1){terminate("event sequence gap");return;}
                    switch(event.getType()) {
                        case "run.created","generation.started" -> activeRun=true;
                        case "generation.completed","generation.failed","generation.cancelled","run.recovery_required" -> activeRun=false;
                        default -> {}
                    }
                    var hydrated=blobs.hydrate(event);
                    if(!fresh(checkpoint,observedAt) || System.nanoTime()-outputObservedAt>TimeUnit.MILLISECONDS.toNanos(maintenance.maxCheckpointAgeMs())) {
                        // A remote object may take longer than the authorization checkpoint.
                        // Reuse the bounded response queue, but do not flush until a fresh
                        // checkpoint (or an explicitly authorized command) permits delivery.
                        if(cursor==received)ackProgress=System.nanoTime();
                        enqueue(hydrated,false);cursor=event.getServerSeq();nextPollAt=0;return;
                    }
                    if(cursor==received)ackProgress=System.nanoTime();
                    send(hydrated);cursor=event.getServerSeq();if(closed)return;
                }
                ready();
            }
        }
        void ready() {
            if(!readySent && binding!=null && cursor>=binding.highWater()) {
                readySent=true;
                send(ServerEvent.newBuilder().setType("session.ready").setExpectedClientSeq(binding.expected()).build());
            }
        }
        void send(ServerEvent event) {
            enqueue(event,true);
        }
        void enqueue(ServerEvent event,boolean flushNow) {
            synchronized(out) {
                if(closed)return;
                if(security!=null && security.enabled() && caller!=null && caller.expiresAt()<=System.currentTimeMillis()){terminateIdentity();return;}
                var built=event.toBuilder().setSessionId(binding==null?"":binding.sessionId()).setConnectionEpoch(binding==null?0:binding.epoch()).build();
                if(pending.size()>=settings.queueEvents() || (long)pendingBytes+built.getSerializedSize()>settings.queueBytes()) {terminate("response queue full");return;}
                if(!flushNow)outputAuthorizationPending=true;
                pending.add(built);pendingBytes+=built.getSerializedSize();if(flushNow)flush();
            }
        }
        void flush() {
            synchronized(out) {
                if(outputAuthorizationPending)return;
                try {
                    while(!closed && !pending.isEmpty() && ((ServerCallStreamObserver<ServerEvent>)out).isReady()) {
                        if(security!=null && security.enabled() && caller!=null && caller.expiresAt()<=System.currentTimeMillis()){terminateIdentity();return;}
                        var event=pending.remove();pendingBytes-=event.getSerializedSize();out.onNext(event);
                    }
                }catch(RuntimeException ex){close();}
            }
        }
        void terminateStale(String reason){
            if(security==null || !security.enabled() || caller==null){terminate(reason);return;}
            if(!identityChecks.tryAcquire()){telemetry.event("runtime.identity_check","deferred");terminate(reason);return;}
            try{if(!callerReadable())terminateIdentity();else terminate(reason);}finally{identityChecks.release();}
        }
        void terminateIdentity(){end(IdentityFailure.rejected());}
        void terminate(String reason) {LOG.debug("Closing RPC: {}",reason);end(Status.FAILED_PRECONDITION.withDescription(reason).asRuntimeException());}
        void end(RuntimeException failure) {
          synchronized(out) {
            if(closed)return;
            try{out.onError(failure);}finally{close();}
          }
        }
        // Do not interrupt an in-flight JDBC operation when a transport disconnects.
        void close(){synchronized(out){
            if(closed)return;closed=true;pending.clear();attached.remove(this);
            // Serialize lease release after any in-flight attach, without JDBC on a Netty callback.
            loop.getQueue().clear();
            try{loop.execute(()->{if(binding!=null){sessions.computeIfPresent(binding.sessionId(),(id,local)->{local.remove(this);return local.isEmpty()?null:local;});releases.release(binding);}});}
            catch(RejectedExecutionException ignored){}
            loop.shutdown();
        }}
    }
}
