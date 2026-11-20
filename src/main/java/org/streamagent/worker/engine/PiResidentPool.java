package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DuplicateKeyException;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.execution.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Java is the only daemon controller. Durable CAS slot/lease authority, not sandbox cleanup. */
public final class PiResidentPool implements AutoCloseable {
    public record Slot(int slot, String generation, long leaseGeneration, String daemon,
        String partition, String container, Path root, String state, String owner, String physical,
        long until, long born, long idle, int tasks, int drain) {}
    public record Lease(Slot slot, DurableStore.Run run, String physical) {}
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ObjectMapper json;
    private final PiPoolSettings config;
    private final EngineContainerIdentity identity;
    private final String daemon, fingerprint, owner=UUID.randomUUID().toString();
    private final AtomicBoolean closed=new AtomicBoolean(), scanning=new AtomicBoolean();
    private volatile boolean draining;
    private final Map<String,Long> deadlines=new ConcurrentHashMap<>();
    private final Map<String,Runnable> active=new ConcurrentHashMap<>();
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("pi-pool-maintenance").factory());
    private final ExecutorService maintenance=Executors.newVirtualThreadPerTaskExecutor();
    public PiResidentPool(JdbcTemplate db, DurableStore store, ObjectMapper json,
        PiPoolSettings config, EngineContainerIdentity identity) throws IOException {
        this.db=db;this.store=store;this.json=json;this.config=config;this.identity=identity;
        identity.requirePlatform();
        if(identity.uid()!=995||identity.gid()!=995)throw new IllegalArgumentException("first-release pool requires UID/GID995");
        Files.createDirectories(config.root(),PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));privateDirectory(config.root());
        daemon=command(List.of("info","--format","{{.ID}}"),5000).strip();
        if(daemon.isEmpty()||daemon.length()>128)throw new IOException("invalid pool daemon identity");
        fingerprint=TextTerms.hash(config.image()+"|"+config.root()+"|"+identity+"|"+config.trust()+"|"+config.capacity()+"|"+config.idleMs()+"|"+config.maxTasks()+"|"+config.maxAgeMs()+"|protocol1");
        draining=config.drain();
        for(int i=0;i<config.capacity();i++)try {
            db.update("INSERT INTO agent_pi_pool_slot(pool_id,slot_id,config_hash,container_generation,lease_generation,daemon_id,partition_hash,container_id,root_path,state,owner_id,physical_id,lease_until,born_at,idle_at,task_count) VALUES(?,?,?,'',0,?,'','','','EMPTY','','',0,0,0,0)",config.poolId(),i,fingerprint,daemon);
        }catch(DuplicateKeyException exists){}
        for(var row:db.queryForList("SELECT config_hash FROM agent_pi_pool_slot WHERE pool_id=?",config.poolId()))
            if(!fingerprint.equals(row.get("config_hash")))throw new IllegalArgumentException("pool configuration changed; drain old pool under original configuration first");
        if(draining)drain();
        timer.scheduleWithFixedDelay(()->{
            if(scanning.compareAndSet(false,true))maintenance.execute(()->{try{tick();}catch(Exception unavailable){}finally{scanning.set(false);}});
        },1000,1000,TimeUnit.MILLISECONDS);
    }
    public PiPoolSettings settings(){return config;}
    public String daemon(){return daemon;}
    public List<Slot> slots(){return db.query("SELECT * FROM agent_pi_pool_slot WHERE pool_id=? ORDER BY slot_id",(r,n)->new Slot(r.getInt("slot_id"),r.getString("container_generation"),r.getLong("lease_generation"),r.getString("daemon_id"),r.getString("partition_hash"),r.getString("container_id"),Path.of(r.getString("root_path").isEmpty()?"/nonexistent":r.getString("root_path")),r.getString("state"),r.getString("owner_id"),r.getString("physical_id"),r.getLong("lease_until"),r.getLong("born_at"),r.getLong("idle_at"),r.getInt("task_count"),r.getInt("drain_flag")),config.poolId());}
    public String partition(DurableStore.Run run, Set<String> tools) {
        var rows=db.queryForList("SELECT s.tenant_id,t.client_id,t.capability_id,t.capability_version,t.definition_json,c.revision,c.grants_json,c.scopes_json FROM agent_session s LEFT JOIN agent_api_task t ON t.session_id=s.session_id LEFT JOIN agent_api_client c ON c.client_id=t.client_id WHERE s.session_id=?",run.sessionId());
        if(rows.size()!=1)throw new CancellationException("pool partition missing");
        var r=rows.getFirst();
        // Non-API sessions receive a per-session partition, never a shared anonymous scope.
        return TextTerms.hash(fingerprint+"|"+r.get("tenant_id")+"|"+Objects.toString(r.get("client_id"),run.sessionId())+"|"+r.get("capability_id")+"|"+r.get("capability_version")+"|"+r.get("definition_json")+"|"+r.get("revision")+"|"+r.get("grants_json")+"|"+r.get("scopes_json")+"|"+new TreeSet<>(tools));
    }
    public Lease acquire(DurableStore.Run run, ExecutionContext context, Set<String> tools) throws IOException {
        checkDaemon();context.checkActive();
        if(closed.get()||draining||db.queryForObject("SELECT COUNT(*) FROM agent_pi_pool_slot WHERE pool_id=? AND drain_flag<>0",Integer.class,config.poolId())>0)throw new EngineEvent.Failure(EngineEvent.Code.BACKPRESSURE);
        String partition=partition(run,tools);
        // At most one bounded eviction pass. No queue and no retry of a started execution.
        for(int pass=0;pass<2;pass++) {
            for(Slot s:slots()) {
                if(!Set.of("IDLE","EMPTY").contains(s.state())||s.drain()!=0)continue;
                boolean fresh=s.state().equals("EMPTY");
                // A resident resource's daemon provenance is immutable. Never adopt an idle
                // record from another daemon merely because that ID is absent locally.
                if(!fresh&&!s.daemon().equals(daemon))continue;
                if(!fresh && (!s.partition().equals(partition)||expired(s))) {
                    retire(s,false);continue;
                }
                String physical=UUID.randomUUID().toString();
                String generation=fresh?UUID.randomUUID().toString():s.generation();
                Path root=fresh?config.root().resolve("p-"+generation):s.root();
                long now=store.now();long next=s.leaseGeneration()+1;
                var acquired=new AtomicBoolean();
                if(!store.fenced(run,()->{
                    if(db.update("UPDATE agent_pi_pool_slot SET state='LEASED',container_generation=?,lease_generation=?,daemon_id=?,partition_hash=?,root_path=?,owner_id=?,physical_id=?,lease_until=?,born_at=?,drain_flag=0 WHERE pool_id=? AND slot_id=? AND state=? AND lease_generation=? AND container_generation=? AND drain_flag=0",
                        generation,next,daemon,partition,root.toString(),owner,physical,now+15000,fresh?now:s.born(),config.poolId(),s.slot(),s.state(),s.leaseGeneration(),s.generation())!=1)return;
                    db.update("INSERT INTO agent_pi_pool_lease(physical_id,pool_id,slot_id,container_generation,lease_generation,daemon_id,partition_hash,run_id,session_id,execution_epoch,worker_owner,owner_id,state,created_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        physical,config.poolId(),s.slot(),generation,next,daemon,partition,run.id(),run.sessionId(),run.epoch(),run.owner(),owner,"PREPARED",now);
                    acquired.set(true);
                }))throw new CancellationException("pool run fenced");
                if(!acquired.get())continue;
                Slot leased=slots().stream().filter(v->v.slot()==s.slot()).findFirst().orElseThrow();
                Lease lease=new Lease(leased,run,physical);
                try {
                    if(fresh) {
                        Files.createDirectory(root,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));privateDirectory(root);
                        create(lease);leased=slots().stream().filter(v->v.slot()==s.slot()).findFirst().orElseThrow();lease=new Lease(leased,run,physical);
                    } else {
                        verify(leased);
                        var health=control(leased,"status",physical);
                        if(!health.path("healthy").asBoolean()||!health.path("active").isNull())throw new IOException("pool not idle");
                        privateDirectory(root);
                        if(Files.exists(root.resolve("task"),LinkOption.NOFOLLOW_LINKS))throw new IOException("pool task data remains");
                    }
                    context.checkActive();return lease;
                } catch(Exception failure) {
                    quarantine(lease);if(failure instanceof IOException e)throw e;
                    if(failure instanceof RuntimeException e)throw e;throw new IOException("pool creation failed",failure);
                }
            }
        }
        throw new EngineEvent.Failure(EngineEvent.Code.BACKPRESSURE);
    }
    private boolean expired(Slot s){long now=store.now();return s.tasks()>=config.maxTasks()||now-s.born()>=config.maxAgeMs()||now-s.idle()>=config.idleMs();}
    private void create(Lease l)throws IOException {
        Slot s=l.slot();checkDaemon();
        List<String>a=new ArrayList<>(List.of("create","--pull=never","--init","--name",name(s),"--network","none","--read-only","--user",identity.dockerUser(),"--cap-drop","ALL","--security-opt","no-new-privileges:true","--pids-limit","32","--memory","512m","--memory-swap","512m","--cpus","1","--ulimit","nofile=256:256","--tmpfs","/tmp:rw,nosuid,nodev,noexec,size=64m,mode=1777","--label","stream-agent.pi-pool="+config.poolId(),"--label","stream-agent.pool-generation="+s.generation(),"--label","stream-agent.pool-partition="+s.partition(),"--label","stream-agent.pool-daemon="+TextTerms.hash(daemon),"--label","stream-agent.pool-config="+fingerprint,"--mount","type=bind,src="+s.root()+",dst=/slot,bind-propagation=rprivate","--entrypoint","node",config.image(),"/opt/pi/relay/pool-supervisor.mjs"));
        String id=command(a,5000).strip();if(!id.matches("[a-f0-9]{64}"))throw new IOException("invalid pool container id");
        if(db.update("UPDATE agent_pi_pool_slot SET container_id=? WHERE pool_id=? AND slot_id=? AND physical_id=? AND owner_id=? AND state='LEASED'",id,config.poolId(),s.slot(),l.physical(),owner)!=1)throw new IOException("pool create completion fenced");
        command(List.of("start",id),5000);
        for(int i=0;i<50;i++) {
            if(Files.exists(s.root().resolve("control.sock"),LinkOption.NOFOLLOW_LINKS))return;
            try{Thread.sleep(50);}catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("interrupted");}
        }
        throw new IOException("pool supervisor not ready");
    }
    private String name(Slot s){return "sa-pip-"+config.poolId()+"-"+s.generation();}
    public Process launch(Lease l)throws IOException {
        assertOwned(l);verify(l.slot());
        if(db.update("UPDATE agent_pi_pool_lease SET state='RUNNING' WHERE physical_id=? AND owner_id=? AND state='PREPARED'",l.physical(),owner)!=1)throw new IOException("pool start fenced");
        return new PiPoolProcess(l.slot().root().resolve("control.sock"),request(l.slot(),"start",l.physical()));
    }
    public void watch(Lease l,long deadline,Runnable stop){deadlines.put(l.physical(),deadline);active.put(l.physical(),stop);}
    public void unwatch(Lease l){active.remove(l.physical());deadlines.remove(l.physical());}
    public boolean cleaned(Lease l){return db.queryForObject("SELECT COUNT(*) FROM agent_pi_pool_lease WHERE physical_id=? AND state='CLEANED'",Integer.class,l.physical())==1;}
    public boolean stopChild(Lease l)throws IOException {
        assertOwned(l);verify(l.slot());
        JsonNode r=control(l.slot(),"stop",l.physical());
        // A PREPARED/start race has no valid cleanup receipt: quarantine, never infer absence.
        boolean receipt=r.path("clean").asBoolean()&&r.path("physical").asText().equals(l.physical())&&r.path("generation").asText().equals(Long.toString(l.slot().leaseGeneration()));
        // Independent daemon process census, not just a task-writable receipt. Only init +
        // the original fixed supervisor can remain. No attach-client or task process is resident.
        String census=command(List.of("top",l.slot().container(),"-eo","pid"),3000).strip();
        var state=json.readTree(command(List.of("inspect",l.slot().container()),3000)).get(0);
        return receipt && census.lines().count()==3 && state.path("State").path("Running").asBoolean() && state.path("RestartCount").asInt()==0 && !state.path("State").path("OOMKilled").asBoolean();
    }
    public boolean release(Lease l) throws IOException {
        assertOwned(l);privateDirectory(l.slot().root());
        if(Files.exists(l.slot().root().resolve("task"),LinkOption.NOFOLLOW_LINKS))throw new IOException("pool data cleanup unproven");
        // Owner CAS keeps a delayed completion/cancel from touching the following lease.
        if(db.update("UPDATE agent_pi_pool_slot SET state='IDLE',physical_id='',owner_id='',lease_until=0,idle_at=?,task_count=task_count+1 WHERE pool_id=? AND slot_id=? AND physical_id=? AND owner_id=? AND lease_generation=? AND state='LEASED'",store.now(),config.poolId(),l.slot().slot(),l.physical(),owner,l.slot().leaseGeneration())!=1)return false;
        db.update("UPDATE agent_pi_pool_lease SET state='CLEANED',cleaned_at=? WHERE physical_id=? AND owner_id=?",store.now(),l.physical(),owner);
        active.remove(l.physical());return true;
    }
    public void quarantine(Lease l) {
        active.remove(l.physical());
        if(db.update("UPDATE agent_pi_pool_slot SET state='QUARANTINED',lease_until=0 WHERE pool_id=? AND slot_id=? AND physical_id=? AND owner_id=? AND lease_generation=? AND state='LEASED'",config.poolId(),l.slot().slot(),l.physical(),owner,l.slot().leaseGeneration())==1) {
            db.update("UPDATE agent_pi_pool_lease SET state='UNKNOWN' WHERE physical_id=? AND state<>'CLEANED'",l.physical());
            try{retire(slots().stream().filter(s->s.slot()==l.slot().slot()).findFirst().orElseThrow(),true);}catch(Exception uncertain){}
        }
    }
    private byte[] request(Slot s,String op,String physical)throws IOException {
        return (json.writeValueAsString(Map.of("v",1,"op",op,"physical",physical,"generation",Long.toString(s.leaseGeneration())))+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
    public JsonNode control(Slot s,String op,String physical)throws IOException {
        Path socket=s.root().resolve("control.sock");
        if(Files.isSymbolicLink(socket)||(int)Files.getAttribute(socket,"unix:uid",LinkOption.NOFOLLOW_LINKS)!=995
            || ((int)Files.getAttribute(socket,"unix:mode",LinkOption.NOFOLLOW_LINKS)&0170000)!=0140000
            ||!Files.getPosixFilePermissions(socket,LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rw-------")))throw new IOException("pool control boundary invalid");
        var p=new PiPoolProcess(socket,request(s,op,physical));
        try {
            var future=new CompletableFuture<byte[]>();
            Thread.ofVirtual().start(()->{try{future.complete(p.getInputStream().readNBytes(4097));}catch(Exception e){future.completeExceptionally(e);}});
            byte[] b=future.get(5000,TimeUnit.MILLISECONDS);if(b.length>4096)throw new IOException("pool control exceeds bound");return json.readTree(b);
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("pool control interrupted");}catch(ExecutionException|TimeoutException e){throw new IOException("pool control unavailable");}
        finally{p.destroy();}
    }
    public EngineEvent.Code exitFailure(Lease l){try{verify(l.slot());var n=json.readTree(command(List.of("inspect",l.slot().container()),3000)).get(0);return n.path("State").path("OOMKilled").asBoolean()?EngineEvent.Code.OOM:EngineEvent.Code.EXITED;}catch(Exception unknown){return EngineEvent.Code.EXITED;}}
    private void assertOwned(Lease l)throws IOException {
        if(db.queryForObject("SELECT COUNT(*) FROM agent_pi_pool_slot WHERE pool_id=? AND slot_id=? AND physical_id=? AND owner_id=? AND lease_generation=? AND container_generation=? AND state='LEASED' AND lease_until>?",Integer.class,config.poolId(),l.slot().slot(),l.physical(),owner,l.slot().leaseGeneration(),l.slot().generation(),store.now())!=1)throw new IOException("pool lease fenced");
        checkDaemon();
    }
    public void verify(Slot s)throws IOException {
        checkDaemon();if(!s.daemon().equals(daemon)||!s.container().matches("[a-f0-9]{64}"))throw new IOException("pool resource identity unknown");
        var n=json.readTree(command(List.of("inspect",s.container()),3000)).get(0);
        var labels=n.path("Config").path("Labels");
        if(!n.path("Id").asText().equals(s.container())||!n.path("Image").asText().equals(config.image())
            ||!labels.path("stream-agent.pi-pool").asText().equals(config.poolId())
            ||!labels.path("stream-agent.pool-generation").asText().equals(s.generation())
            ||!labels.path("stream-agent.pool-partition").asText().equals(s.partition())
            ||!labels.path("stream-agent.pool-daemon").asText().equals(TextTerms.hash(daemon))
            ||!labels.path("stream-agent.pool-config").asText().equals(fingerprint))throw new IOException("pool identity mismatch");
        if(!s.generation().matches("[a-f0-9-]{36}")||!s.root().equals(config.root().resolve("p-"+s.generation())))throw new IOException("forged pool root");
        var host=n.path("HostConfig");boolean mount=false;
        for(var m:n.path("Mounts")) {
            if(m.path("Destination").asText().equals("/slot"))mount=m.path("Type").asText().equals("bind")&&m.path("Source").asText().equals(s.root().toString())&&m.path("RW").asBoolean()&&m.path("Propagation").asText().equals("rprivate");
            else if(!m.path("Destination").asText().equals("/tmp"))throw new IOException("unexpected pool mount");
        }
        if(!mount||!n.path("Config").path("User").asText().equals(identity.dockerUser())||!host.path("NetworkMode").asText().equals("none")
            ||!host.path("ReadonlyRootfs").asBoolean()||host.path("Memory").asLong()!=536870912L||host.path("MemorySwap").asLong()!=536870912L
            ||host.path("PidsLimit").asInt()!=32||host.path("NanoCpus").asLong()!=1000000000L||!host.path("Init").asBoolean()
            ||!host.path("CapDrop").toString().equals("[\"ALL\"]")||!host.path("SecurityOpt").toString().contains("no-new-privileges"))throw new IOException("pool immutable sandbox configuration mismatch");
        privateDirectory(s.root());
    }
    private void checkDaemon()throws IOException {if(!daemon.equals(command(List.of("info","--format","{{.ID}}"),3000).strip()))throw new IOException("pool daemon changed");}
    private void retire(Slot s,boolean uncertain)throws IOException {
        if(!s.daemon().equals(daemon))return; // Never touch resources on another daemon.
        if(!Set.of("IDLE","QUARANTINED","RECOVERING").contains(s.state()))return;
        if(s.container().isEmpty()) {
            // A positive exact-name/labels/digest observation can recover a lost create reply.
            // An absent name cannot fence an outstanding daemon create request.
            checkDaemon();var n=json.readTree(command(List.of("inspect",name(s)),3000)).get(0);
            String id=n.path("Id").asText();
            var found=new Slot(s.slot(),s.generation(),s.leaseGeneration(),s.daemon(),s.partition(),id,s.root(),s.state(),s.owner(),s.physical(),s.until(),s.born(),s.idle(),s.tasks(),s.drain());
            verify(found);
            if(db.update("UPDATE agent_pi_pool_slot SET container_id=? WHERE pool_id=? AND slot_id=? AND container_generation=? AND lease_generation=? AND container_id='' AND state=?",id,config.poolId(),s.slot(),s.generation(),s.leaseGeneration(),s.state())!=1)return;
            s=found;
        }
        if(db.update("UPDATE agent_pi_pool_slot SET state='REMOVING',owner_id=?,lease_until=? WHERE pool_id=? AND slot_id=? AND container_generation=? AND lease_generation=? AND state=?",owner,store.now()+15000,config.poolId(),s.slot(),s.generation(),s.leaseGeneration(),s.state())!=1)return;
        try {
            // Blank-ID/in-flight create has no absence proof. Keep UNKNOWN for operator quiescence.
            if(!s.generation().matches("[a-f0-9-]{36}")||!s.root().equals(config.root().resolve("p-"+s.generation())))throw new IOException("forged pool root");
            if(!s.container().matches("[a-f0-9]{64}"))throw new IOException("pool create outcome unknown");
            checkDaemon();
            String listed=command(List.of("ps","-a","--no-trunc","--filter","id="+s.container(),"--format","{{.ID}}"),3000).strip();
            if(!listed.isEmpty()){verify(s);command(List.of("rm","-f",s.container()),5000);}
            if(command(List.of("ps","-a","--no-trunc","--filter","id="+s.container(),"--format","{{.ID}}"),3000).contains(s.container()))throw new IOException("pool removal uncertain");
            checkDaemon();deleteOwnedTree(s.root());
            if(!s.physical().isEmpty())db.update("UPDATE agent_pi_pool_lease SET state='CLEANED',cleaned_at=? WHERE physical_id=? AND container_generation=? AND lease_generation=?",store.now(),s.physical(),s.generation(),s.leaseGeneration());
            db.update("UPDATE agent_pi_pool_slot SET state='EMPTY',container_id='',physical_id='',owner_id='',lease_until=0,root_path='',container_generation='',partition_hash='',task_count=0 WHERE pool_id=? AND slot_id=? AND owner_id=? AND state='REMOVING'",config.poolId(),s.slot(),owner);
        }catch(IOException|RuntimeException e){db.update("UPDATE agent_pi_pool_slot SET state='QUARANTINED' WHERE pool_id=? AND slot_id=? AND owner_id=? AND state='REMOVING'",config.poolId(),s.slot(),owner);throw e;}
    }
    public void drain(){draining=true;db.update("UPDATE agent_pi_pool_slot SET drain_flag=1 WHERE pool_id=?",config.poolId());}
    public void tick()throws IOException {
        checkDaemon();long now=store.now();
        if(db.queryForObject("SELECT COUNT(*) FROM agent_pi_pool_slot WHERE pool_id=? AND drain_flag<>0",Integer.class,config.poolId())>0)drain();
        for(var s:slots()) {
            if(s.state().equals("LEASED")) {
                var rows=db.queryForList("SELECT run_id,execution_epoch,worker_owner FROM agent_pi_pool_lease WHERE physical_id=?",s.physical());
                var r=rows.isEmpty()?null:rows.getFirst();var run=r==null?null:store.run((String)r.get("run_id"));
                boolean live=run!=null&&run.epoch()==((Number)r.get("execution_epoch")).longValue()&&run.owner().equals(r.get("worker_owner"))&&store.active(run);
                if(s.owner().equals(owner)&&active.containsKey(s.physical())) {
                    if(live&&!closed.get()&&System.nanoTime()<deadlines.getOrDefault(s.physical(),0L))db.update("UPDATE agent_pi_pool_slot SET lease_until=? WHERE pool_id=? AND slot_id=? AND physical_id=? AND owner_id=? AND state='LEASED' AND lease_until>?",now+15000,config.poolId(),s.slot(),s.physical(),owner,now);
                    else {var close=active.get(s.physical());if(close!=null)close.run();}
                }else if(s.until()<now) {
                    if(db.update("UPDATE agent_pi_pool_slot SET state='RECOVERING' WHERE pool_id=? AND slot_id=? AND physical_id=? AND lease_generation=? AND state='LEASED' AND lease_until<?",config.poolId(),s.slot(),s.physical(),s.leaseGeneration(),now)==1) {
                        Slot recovery=slots().stream().filter(x->x.slot()==s.slot()).findFirst().orElseThrow();retire(recovery,true);
                    }
                }
            } else if(s.state().equals("REMOVING")&&s.until()<now) {
                db.update("UPDATE agent_pi_pool_slot SET state='QUARANTINED' WHERE pool_id=? AND slot_id=? AND state='REMOVING' AND lease_until<?",config.poolId(),s.slot(),now);
            } else if(s.state().equals("RECOVERING"))retire(s,true);
            else if(s.state().equals("IDLE")) {
                boolean healthy=true;
                if(!draining&&s.drain()==0&&!expired(s))try {
                    verify(s);var health=control(s,"status",UUID.randomUUID().toString());
                    var state=json.readTree(command(List.of("inspect",s.container()),3000)).get(0);
                    healthy=health.path("healthy").asBoolean()&&health.path("active").isNull()&&state.path("State").path("Running").asBoolean()&&!state.path("State").path("OOMKilled").asBoolean()&&state.path("RestartCount").asInt()==0;
                }catch(IOException|RuntimeException unavailable){healthy=false;}
                if(draining||s.drain()!=0||expired(s)||!healthy)retire(s,false);
            }
            else if(s.state().equals("QUARANTINED"))retire(s,true);
        }
    }
    public static void privateDirectory(Path p)throws IOException {
        if(!p.isAbsolute()||!p.toRealPath().equals(p.normalize())||!Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)
            ||(int)Files.getAttribute(p,"unix:uid",LinkOption.NOFOLLOW_LINKS)!=995
            ||!Files.getPosixFilePermissions(p,LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rwx------")))throw new IOException("pool private boundary invalid");
    }
    public void deleteOwnedTree(Path p)throws IOException {
        if(!p.toAbsolutePath().normalize().startsWith(config.root())||p.equals(config.root()))throw new IOException("pool delete outside boundary");
        // walkFileTree does not follow links, including a malicious descendant replacement.
        try {Files.readAttributes(p,java.nio.file.attribute.BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);}catch(NoSuchFileException absent){return;}
        Files.walkFileTree(p,new SimpleFileVisitor<Path>(){
            public FileVisitResult visitFile(Path f,java.nio.file.attribute.BasicFileAttributes a)throws IOException{Files.delete(f);return FileVisitResult.CONTINUE;}
            public FileVisitResult postVisitDirectory(Path d,IOException e)throws IOException{if(e!=null)throw e;Files.delete(d);return FileVisitResult.CONTINUE;}
        });
    }
    private ProcessBuilder builder(List<String> args){var a=new ArrayList<String>();a.add(config.docker());a.addAll(args);return new ProcessBuilder(a).redirectError(ProcessBuilder.Redirect.DISCARD);}
    public String command(List<String> args,long ms)throws IOException {
        Process p=builder(args).start();try {
            p.getOutputStream().close();var result=new CompletableFuture<byte[]>();
            Thread.ofVirtual().start(()->{try{byte[] b=p.getInputStream().readNBytes(65537);if(b.length>65536)result.completeExceptionally(new IOException("pool metadata exceeds limit"));else result.complete(b);}catch(IOException e){result.completeExceptionally(e);}});
            if(!p.waitFor(ms,TimeUnit.MILLISECONDS)||p.exitValue()!=0)throw new IOException("pool Docker operation failed");
            return new String(result.get(ms,TimeUnit.MILLISECONDS),java.nio.charset.StandardCharsets.UTF_8);
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException("pool interrupted");}catch(ExecutionException|TimeoutException e){throw new IOException("pool metadata unavailable");}
        finally{p.destroyForcibly();p.getInputStream().close();}
    }
    public void close(){if(!closed.compareAndSet(false,true))return;timer.shutdownNow();for(var stop:List.copyOf(active.values()))stop.run();maintenance.shutdownNow();}
}
