package org.streamagent;

import io.grpc.Status;
import io.grpc.stub.*;
import org.streamagent.durable.*;
import org.streamagent.proto.*;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.*;

/** RPC owns a connection, not task execution. Durable events are always read in DB order. */
public class SessionRuntime extends SessionServiceGrpc.SessionServiceImplBase {
    private final DurableStore store;
    private final RunWorker worker;
    private final org.streamagent.output.OutputLog log;
    private final org.streamagent.output.AudioStorage blobs;
    public SessionRuntime(DurableStore store, RunWorker worker, org.streamagent.output.OutputLog log, org.streamagent.output.AudioStorage blobs) {this.store=store;this.worker=worker;this.log=log;this.blobs=blobs;}
    @Override public StreamObserver<ClientEvent> connect(StreamObserver<ServerEvent> response) {
        var state=new Connection(response);
        ((ServerCallStreamObserver<ServerEvent>)response).setOnCancelHandler(state::close);
        return new StreamObserver<>() {
            public void onNext(ClientEvent event) {state.submit(()->state.handle(event));}
            public void onError(Throwable t) {state.close();}
            public void onCompleted() {state.close();}
        };
    }
    private final class Connection {
        final StreamObserver<ServerEvent> out;
        final ScheduledThreadPoolExecutor loop=new ScheduledThreadPoolExecutor(1);
        final ByteArrayOutputStream audio=new ByteArrayOutputStream();
        DurableStore.Binding binding;

        long cursor, received;
        boolean overrun, readySent;
        volatile boolean closed;
        Connection(StreamObserver<ServerEvent> out) {
            this.out=out;loop.setRemoveOnCancelPolicy(true);
            loop.scheduleWithFixedDelay(()->safe(this::drain),100,100,TimeUnit.MILLISECONDS);
        }
        void submit(Runnable action) {
            if(closed)return;
            if(loop.getQueue().size()>=128) {terminate("connection queue full");return;}
            try{loop.execute(()->safe(action));}catch(RejectedExecutionException ignored){}
        }
        void safe(Runnable action) {
            if(closed)return;
            try{action.run();}
            catch(DurableStore.ProtocolException ex) {
                send(ServerEvent.newBuilder().setType("command.nack").setText(ex.code).setExpectedClientSeq(ex.expected).build());
            }catch(Exception ex){terminate("output storage or payload unavailable; reconnect to retry");}
        }
        void handle(ClientEvent event) throws RuntimeException {
            if(event.hasResume()) {
                if(binding!=null)throw new DurableStore.ProtocolException("already_attached",0);
                var r=event.getResume();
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
            if(!store.owns(binding)){terminate("stale connection");return;}
            if(event.hasEventAck()) {
                long ack=event.getEventAck().getServerSeq();store.acknowledge(binding,ack,cursor);received=Math.max(received,ack);return;
            }
            if(event.hasPlaybackAck()){if(event.getPlaybackAck().getDiscarded())store.discarded(binding,event.getPlaybackAck().getGenerationId());else store.played(binding,event.getPlaybackAck().getGenerationId(),event.getPlaybackAck().getOutputSeq());return;}
            if(event.hasAudioStart()){audio.reset();overrun=false;return;}
            if(event.hasAudio()) {
                int count=event.getAudio().size();
                if(count==0 || count>6400 || count%2!=0){send(ServerEvent.newBuilder().setType("error").setText("invalid PCM16 chunk").build());return;}
                if(overrun)return;
                if(audio.size()+count>960000){audio.reset();overrun=true;send(ServerEvent.newBuilder().setType("error").setText("audio.overrun").build());return;}
                audio.writeBytes(event.getAudio().toByteArray());return;
            }
            String type=event.hasText()?"text.submit":event.hasInterruptGeneration()?"interrupt":event.hasRetryRun()?"run.retry":"audio.end";
            if(event.hasAudioEnd()&&overrun){overrun=false;audio.reset();throw new DurableStore.ProtocolException("audio_discarded",0);}
            byte[] pcm=event.hasAudioEnd()?audio.toByteArray():null;
            var command=new DurableStore.Command(event.getCommandId(),event.getClientSeq(),type,event.getText(),event.hasRetryRun()?event.getRetryRun():event.getInterruptGeneration(),pcm);
            var result=store.accept(binding,command);
            if(event.hasAudioEnd()||event.hasText()){audio.reset();overrun=false;}
            worker.reconcile();drain();
            send(ServerEvent.newBuilder().setType("command.ack").setCommandId(event.getCommandId()).setGenerationId(result.runId()).setExpectedClientSeq(result.expected()).setText(result.duplicate()?"duplicate":"accepted").build());
        }
        void drain() {
            if(binding==null||closed)return;
            if(!store.owns(binding)){terminate("stale connection");return;}
            for(int batch=0;batch<8;batch++) {
                if(!((ServerCallStreamObserver<ServerEvent>)out).isReady())return;
                long available=32-(cursor-received);
                if(available<=0)return;
                var events=log.read(binding.sessionId(),cursor,(int)Math.min(32,available));
                if(events.isEmpty()){ready();return;}
                for(var event:events) {
                    if(event.getServerSeq()!=cursor+1){terminate("event sequence gap");return;}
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
            try{out.onNext(event.toBuilder().setSessionId(binding==null?"":binding.sessionId()).setConnectionEpoch(binding==null?0:binding.epoch()).build());}
            catch(RuntimeException ex){close();}
          }
        }
        void terminate(String reason) {
          synchronized(out) {
            if(closed)return;
            try{out.onError(Status.FAILED_PRECONDITION.withDescription(reason).asRuntimeException());}finally{close();}
          }
        }
        void close(){closed=true;loop.shutdownNow();}
    }
}
