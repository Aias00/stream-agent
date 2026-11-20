package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.persistence.DurableStore;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Production transport selected only by the operator switch. Each handle is a fresh exec stream. */
public final class PiPoolRuntime extends PiContainerRuntime {
    private final PiResidentPool pool;
    private final DurableStore store;
    private final ObjectMapper json;
    private final PiObservationStore observations;
    private final Path preparationRoot;
    public PiPoolRuntime(PiResidentPool pool,DurableStore store,SandboxExecutions journal,
        ObjectMapper json,EngineContainerIdentity identity,PiObservationStore observations,Path preparationRoot) {
        super(null,store,journal,json,identity);
        this.pool=pool;this.store=store;this.json=json;this.observations=observations;this.preparationRoot=preparationRoot.toAbsolutePath().normalize();
    }
    @Override public Handle start(ProcessBuilder ignored,Path directory,String model,
        RunModelProxy.Grant grant,EngineToolServer tools,Set<String> allowed,ExecutionContext context)throws IOException {
        context.checkActive();PiResidentPool.privateDirectory(directory);
        if(!directory.getParent().equals(preparationRoot.toRealPath())||!directory.getFileName().toString().matches("pi-run-[A-Za-z0-9_-]{1,40}"))throw new IOException("forged pool preparation path");
        Path agent=directory.resolve("agent");
        if(Files.isSymbolicLink(agent)||!Files.isDirectory(agent,LinkOption.NOFOLLOW_LINKS))throw new IOException("pool preparation agent path invalid");
        Files.setPosixFilePermissions(agent,PosixFilePermissions.fromString("rwx------"));
        for(Path p:List.of(agent.resolve("models.json"),agent.resolve("mcp.json"),directory.resolve("system-prompt.txt")))if(Files.exists(p,LinkOption.NOFOLLOW_LINKS)){
            if(!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)||Files.isSymbolicLink(p))throw new IOException("pool preparation file invalid");
            Files.setPosixFilePermissions(p,PosixFilePermissions.fromString("rw-------"));
        }
        var run=store.run(context.runId());
        if(run==null||run.epoch()!=context.epoch()||!run.sessionId().equals(context.sessionId())||!store.active(run))throw new java.util.concurrent.CancellationException("pool owner fenced");
        var lease=pool.acquire(run,context,allowed);
        Path task=lease.slot().root().resolve("task"),channels=task.resolve("channels");
        var relays=new ArrayList<EngineSocketRelay>();PiObservationCollector collector=null;
        Process attached=null;boolean returned=false;
        try {
            for(Path p:List.of(task,channels,task.resolve("tmp")))Files.createDirectory(p,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            relays.add(new EngineSocketRelay(channels.resolve("model.sock"),target(grant.baseUrl())));
            var manifest=json.createObjectNode();manifest.putObject("model").put("name",model).put("token",grant.token());
            if(tools!=null) {
                var m=tools.manifest();relays.add(new EngineSocketRelay(channels.resolve("mcp.sock"),target((String)m.get("url"))));
                var t=manifest.putObject("tools").put("token",(String)m.get("token"));var names=t.putArray("names");allowed.stream().sorted().forEach(names::add);
            }
            file(channels.resolve("manifest.json"),json.writeValueAsString(manifest));
            if(Files.exists(directory.resolve("system-prompt.txt")))file(channels.resolve("system-prompt.txt"),Files.readString(directory.resolve("system-prompt.txt")));
            if(observations!=null)try{collector=new PiObservationCollector(channels.resolve("o.sock"),allowed,observations);collector.bindOwned(context,lease.physical());}catch(IOException|RuntimeException unavailable){if(collector!=null)collector.close();collector=null;}
            EngineContainerLifecycle.validateChannelDirectory(channels,new EngineContainerIdentity(995,995));
            context.checkActive();attached=pool.launch(lease);
            final Process process=attached;final PiObservationCollector reporting=collector;
            var handle=new Handle(){
                final AtomicBoolean closing=new AtomicBoolean();final java.util.concurrent.CountDownLatch finished=new java.util.concurrent.CountDownLatch(1);volatile boolean cleaned;Runnable capture=()->{};
                public Process process(){return process;}
                public String executionId(){return lease.physical();}
                public EngineEvent.Code exitFailure(){return pool.exitFailure(lease);}
                public synchronized void beforeClose(Runnable c){if(closing.get())c.run();else capture=Objects.requireNonNull(c);}
                public boolean stop(){close();try{finished.await(10,java.util.concurrent.TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}return cleaned;}
                public void close(){
                    synchronized(this){if(!closing.compareAndSet(false,true))return;try{capture.run();}catch(RuntimeException ignored){}}
                    boolean childClean=false;
                    try{childClean=pool.stopChild(lease);}catch(Exception uncertain){}
                    // Private reporting capture precedes grant/channel teardown. Best effort only.
                    if(reporting!=null)reporting.close();grant.close();if(tools!=null)tools.close();relays.forEach(EngineSocketRelay::close);
                    try{process.getOutputStream().close();process.getInputStream().close();process.getErrorStream().close();}catch(IOException ignored){}
                    process.destroyForcibly();
                    try {
                        if(!process.waitFor(2,java.util.concurrent.TimeUnit.SECONDS))childClean=false;
                        if(childClean){pool.deleteOwnedTree(task);cleaned=pool.release(lease);}
                    }catch(Exception uncertain){if(uncertain instanceof InterruptedException)Thread.currentThread().interrupt();}
                    if(!cleaned)try{pool.quarantine(lease);cleaned=poolLeaseCleaned();}catch(RuntimeException unavailable){}
                    pool.unwatch(lease);finished.countDown();
                }
                private boolean poolLeaseCleaned(){return pool.cleaned(lease);}
            };
            pool.watch(lease,context.deadlineNanos(),handle::close);returned=true;return handle;
        }finally {
            if(!returned){if(collector!=null)collector.close();grant.close();if(tools!=null)tools.close();relays.forEach(EngineSocketRelay::close);if(attached!=null)attached.destroyForcibly();pool.quarantine(lease);}
        }
    }
    private static InetSocketAddress target(String url){var u=URI.create(url);if(!u.getScheme().equals("http")||!u.getHost().equals("127.0.0.1")||u.getPort()<1)throw new IllegalArgumentException("pool fixed loopback target required");return new InetSocketAddress("127.0.0.1",u.getPort());}
    private static void file(Path p,String value)throws IOException{Files.writeString(p,value,StandardOpenOption.CREATE_NEW);Files.setPosixFilePermissions(p,PosixFilePermissions.fromString("rw-------"));}
}
