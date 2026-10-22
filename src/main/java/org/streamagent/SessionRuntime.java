package org.streamagent;

import io.grpc.Status;
import io.grpc.stub.*;
import org.streamagent.durable.*;
import org.streamagent.proto.*;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.*;

/** RPC owns a connection, not task execution. Durable events are always read in DB order. */
public class SessionRuntime extends SessionServiceGrpc.SessionServiceImplBase {
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(SessionRuntime.class);
    private final DurableStore store;
    private final org.streamagent.output.OutputLog log;
    private final org.streamagent.output.AudioStorage blobs;
    private final TransportSettings settings;
    private final org.streamagent.observability.ExecutionTelemetry telemetry;
    private final org.streamagent.security.SessionSecurity security;
    private final Semaphore connections;
    public SessionRuntime(DurableStore store, org.streamagent.output.OutputLog log, org.streamagent.output.AudioStorage blobs, TransportSettings settings, org.streamagent.observability.ExecutionTelemetry telemetry) {this(store,log,blobs,settings,telemetry,null);}
    public SessionRuntime(DurableStore store, org.streamagent.output.OutputLog log, org.streamagent.output.AudioStorage blobs, TransportSettings settings, org.streamagent.observability.ExecutionTelemetry telemetry,org.streamagent.security.SessionSecurity security) {this.telemetry=telemetry;this.store=store;this.log=log;this.blobs=blobs;this.settings=settings;this.security=security;this.connections=new Semaphore(settings.maxConnections());}
    @Override public StreamObserver<ClientEvent> connect(StreamObserver<ServerEvent> response) {
        var rpc=(ServerCallStreamObserver<ServerEvent>)response;
        if(!connections.tryAcquire()) {
            response.onError(Status.RESOURCE_EXHAUSTED.withDescription("connection limit").asRuntimeException());
            return new StreamObserver<>() {public void onNext(ClientEvent e){} public void onError(Throwable t){} public void onCompleted(){}};
        }
        rpc.disableAutoRequest();
        var state=new Connection(response);
        rpc.request(1);
        ((ServerCallStreamObserver<ServerEvent>)response).setOnCancelHandler(state::close);
        return new StreamObserver<>() {
            public void onNext(ClientEvent event) {state.submit(event.getSerializedSize(),()-> {try{state.handle(event);}finally{if(!state.closed)rpc.request(1);}});}
            public void onError(Throwable t) {state.close();}
            public void onCompleted() {synchronized(response){if(!state.closed){response.onCompleted();state.close();}}}
        };
    }
    private final class Connection {
        final StreamObserver<ServerEvent> out;
        final ScheduledThreadPoolExecutor loop=new ScheduledThreadPoolExecutor(1);
        final ByteArrayOutputStream audio=new ByteArrayOutputStream();
        DurableStore.Binding binding;
        org.streamagent.security.SessionSecurity.Identity caller;

        final java.util.ArrayDeque<ServerEvent> pending=new java.util.ArrayDeque<>();
        int pendingBytes;
        final java.util.concurrent.atomic.AtomicInteger inboundBytes=new java.util.concurrent.atomic.AtomicInteger();
        final long openedAt=System.nanoTime();
        long lastInput=openedAt, ackProgress=lastInput, lastProbeAt=openedAt;
        long rateAt=lastInput;
        double tokens=settings.commandBurst();
        long cursor, received;
        boolean overrun, readySent;
        volatile boolean closed;
        Connection(StreamObserver<ServerEvent> out) {
            this.out=out;loop.setRemoveOnCancelPolicy(true);
            loop.scheduleWithFixedDelay(()->safe(this::drain),100,100,TimeUnit.MILLISECONDS);
        }
        void submit(int bytes, Runnable action) {
            if(closed)return;
            if(loop.getQueue().size()>=settings.queueEvents() || inboundBytes.addAndGet(bytes)>settings.queueBytes()) {terminate("connection queue full");return;}
            try{loop.execute(()-> {try{safe(action);}finally{inboundBytes.addAndGet(-bytes);}});}catch(RejectedExecutionException ignored){}
        }
        void safe(Runnable action) {
            if(closed)return;
            try{action.run();}
            catch(org.streamagent.security.TenantGovernance.Limited ex){send(ServerEvent.newBuilder().setType("command.nack").setText("tenant_quota_exceeded").build());}
            catch(DurableStore.ProtocolException ex) {
                send(ServerEvent.newBuilder().setType("command.nack").setText(ex.code).setExpectedClientSeq(ex.expected).build());
            }catch(Exception ex){terminate("output storage or payload unavailable; reconnect to retry");}
        }
        void handle(ClientEvent event) throws RuntimeException {
            lastInput=System.nanoTime();
            if(event.getSerializedSize()>settings.maxFrameBytes()+1024) {terminate("message too large");return;}
            if(event.hasResume()) {
                if(binding!=null)throw new DurableStore.ProtocolException("already_attached",0);
                var r=event.getResume();
                String proof=r.getIdentityToken();
                if(security!=null) {
                    caller=security.currentCaller(r.getSessionId(),proof.startsWith("Bearer ")?proof:"Bearer "+proof,"runs:read",true);
                    if(security.enabled())store.refreshIdentity(r.getSessionId(),r.getResumeToken(),r.getClientStreamId(),caller);
                }
                binding=store.attach(r.getSessionId(),r.getResumeToken(),r.getClientStreamId(),r.getLastServerSeq());cursor=r.getLastServerSeq();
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
            if(!store.owns(binding) || !callerReadable()){terminate("stale connection or current identity expired");return;}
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
        void drain() {
            if(closed)return;
            long at=System.nanoTime();
            if(at-(binding==null?openedAt:lastInput)>TimeUnit.MILLISECONDS.toNanos(binding==null?settings.connectTimeoutMs():settings.heartbeatTimeoutMs())) {terminate("connection idle timeout");return;}
            if(cursor>received && at-ackProgress>TimeUnit.MILLISECONDS.toNanos(settings.ackTimeoutMs())) {terminate("event ACK timeout");return;}
            if(binding!=null && (!store.owns(binding) || !callerReadable())){terminate("stale or expired session or current identity");return;}
            // Background browser timers may be throttled beyond the input timeout.
            if(readySent && at-lastProbeAt>=TimeUnit.MILLISECONDS.toNanos(settings.heartbeatIntervalMs())) {
                lastProbeAt=at;
                send(ServerEvent.newBuilder().setType("heartbeat.ping").setRequestId(java.util.UUID.randomUUID().toString()).build());
            }
            flush();
            if(binding==null||!pending.isEmpty())return;
            if(!store.owns(binding)){terminate("stale connection");return;}
            for(int batch=0;batch<8;batch++) {
                if(!((ServerCallStreamObserver<ServerEvent>)out).isReady())return;
                long available=32-(cursor-received);
                if(available<=0)return;
                var events=log.read(binding.sessionId(),cursor,(int)Math.min(32,available));
                if(events.isEmpty()){ready();return;}
                for(var event:events) {
                    if(!((ServerCallStreamObserver<ServerEvent>)out).isReady() || !pending.isEmpty())return;
                    if(event.getServerSeq()!=cursor+1){terminate("event sequence gap");return;}
                    if(cursor==received)ackProgress=System.nanoTime();
                    send(blobs.hydrate(event));cursor=event.getServerSeq();if(closed)return;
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
            synchronized(out) {
                if(closed)return;
                if(security!=null && security.enabled() && caller!=null && caller.expiresAt()<=System.currentTimeMillis()){terminate("current identity expired");return;}
                var built=event.toBuilder().setSessionId(binding==null?"":binding.sessionId()).setConnectionEpoch(binding==null?0:binding.epoch()).build();
                if(pending.size()>=settings.queueEvents() || (long)pendingBytes+built.getSerializedSize()>settings.queueBytes()) {terminate("response queue full");return;}
                pending.add(built);pendingBytes+=built.getSerializedSize();flush();
            }
        }
        void flush() {
            synchronized(out) {
                try {
                    while(!closed && !pending.isEmpty() && ((ServerCallStreamObserver<ServerEvent>)out).isReady()) {
                        if(security!=null && security.enabled() && caller!=null && caller.expiresAt()<=System.currentTimeMillis()){terminate("current identity expired");return;}
                        var event=pending.remove();pendingBytes-=event.getSerializedSize();out.onNext(event);
                    }
                }catch(RuntimeException ex){close();}
            }
        }
        void terminate(String reason) {
          synchronized(out) {
            if(closed)return;
            LOG.info("Closing RPC: {}",reason);
            try{out.onError(Status.FAILED_PRECONDITION.withDescription(reason).asRuntimeException());}finally{close();}
          }
        }
        // Do not interrupt an in-flight JDBC operation when a transport disconnects.
        void close(){synchronized(out){if(closed)return;closed=true;loop.shutdown();pending.clear();connections.release();}}
    }
}
