package org.streamagent.domain.review;

import org.streamagent.domain.access.ApiProblem;
import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Business cache maintenance only. Not a ResourceProvider, agent tool, URL or ref API. */
final class ReviewSourceCache {
    static final String REMOTE="https://github.com/apache/shenyu.git";
    record Result(int exit, String text) {}
    interface Git { Result run(Path path, long deadline, String... args); }
    private final Path cache;
    private final Git git;
    ReviewSourceCache(Path cache, Git git) {this.cache=cache;this.git=git;}
    static String sha(String value) {return ReviewStore.sha(value);}
    static void safePath(Path path) {
        try {
            if(!path.isAbsolute() || !path.normalize().equals(path)) throw new IOException();
            for(Path p=path;p!=null;p=p.getParent()) if(Files.isSymbolicLink(p))throw new IOException();
            if(!Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(path.resolve("HEAD"),LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(path.resolve("HEAD"))
                    || !Files.isDirectory(path.resolve("objects"),LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(path.resolve("config"))
                    || Files.exists(path.resolve("stream-agent-maintenance-blocked"),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(path.resolve("objects/info/alternates"),LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(path.resolve("objects/info/http-alternates"),LinkOption.NOFOLLOW_LINKS))throw new IOException();
            // Object/ref symlinks could make a source escape its owned cache even without a checkout.
            try(var walk=Files.walk(path)) {
                var it=walk.iterator();int n=0;
                while(it.hasNext()){if(++n>200000 || Files.isSymbolicLink(it.next()))throw new IOException();}
            }
        }catch(IOException e){throw new ApiProblem(409,"REVIEW_SOURCE_PATH_UNSAFE");}
    }
    private String checked(long deadline,String...args) {
        var r=git.run(cache,deadline,args);
        if(r.exit()!=0)throw new ApiProblem(409,"REVIEW_SOURCE_COMMAND_FAILED");
        return r.text().strip();
    }
    private void configuration(long deadline) {
        if(!checked(deadline,"rev-parse","--is-bare-repository").equals("true"))throw new ApiProblem(409,"REVIEW_SOURCE_NOT_BARE");
        String raw=checked(deadline,"config","--local","--null","--list");
        for(String row:raw.split("\u0000")) {
            if(row.isEmpty())continue;
            int at=row.indexOf('\n');if(at<1)throw new ApiProblem(409,"REVIEW_SOURCE_CONFIG_UNSAFE");
            String k=row.substring(0,at),v=row.substring(at+1);
            boolean safe=switch(k) {
                case "core.repositoryformatversion" -> Set.of("0","1").contains(v);
                case "core.filemode","core.logallrefupdates","core.ignorecase","core.precomposeunicode" -> Set.of("true","false").contains(v);
                case "core.bare" -> v.equals("true");
                case "core.sharedrepository" -> v.equals("0640");
                case "remote.origin.tagopt" -> v.equals("--no-tags");
                case "gc.auto" -> v.equals("0");
                case "maintenance.auto","fetch.prune" -> v.equals("false");
                case "extensions.objectformat" -> Set.of("sha1","sha256").contains(v);
                case "remote.origin.url" -> v.equals(REMOTE);
                case "remote.origin.fetch" -> v.equals("+refs/*:refs/*") || v.equals("+refs/heads/*:refs/remotes/origin/*");
                case "remote.origin.mirror" -> v.equals("true");
                default -> false;
            };
            if(!safe)throw new ApiProblem(409,"REVIEW_SOURCE_CONFIG_UNSAFE");
        }
    }
    private void ensure(String revision,long deadline) {
        revision=sha(revision);
        if(git.run(cache,deadline,"cat-file","-e",revision+"^{commit}").exit()!=0) {
            Path shallowLock=cache.resolve("shallow.lock");
            boolean existed=Files.exists(shallowLock,LinkOption.NOFOLLOW_LINKS);
            try {
                checked(deadline,"fetch","--no-tags","--no-recurse-submodules","--no-write-fetch-head",
                        "--no-auto-maintenance","--depth=1","--",REMOTE,revision);
            } catch(RuntimeException failure) {
                if(!existed && Files.exists(shallowLock,LinkOption.NOFOLLOW_LINKS)) {
                    try {Files.move(shallowLock,cache.resolve("stream-agent-aborted-"+UUID.randomUUID()+".lock"));}
                    catch(IOException unsafe){throw new ApiProblem(409,"REVIEW_SOURCE_CLEANUP_UNCONFIRMED");}
                }
                throw failure;
            }
            checked(deadline,"cat-file","-e",revision+"^{commit}");
        }
        // Traverses the pinned commit's tree closure. Shallow history is fine; missing trees/blobs are not.
        String objects=checked(deadline,"rev-list","--objects","--no-object-names","--missing=print","--max-count=1",revision);
        if(objects.isEmpty() || objects.lines().anyMatch(x->!x.matches("[a-f0-9]{40}|[a-f0-9]{64}")))
            throw new ApiProblem(409,"REVIEW_SOURCE_OBJECTS_INCOMPLETE");
    }
    String prepare(String base,String head,java.util.function.Supplier<String> comparison) {
        sha(base);sha(head);safePath(cache);
        Path lock=cache.resolve("stream-agent-fetch.lock");
        if(Files.isSymbolicLink(lock))throw new ApiProblem(409,"REVIEW_SOURCE_PATH_UNSAFE");
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(90);
        try(var channel=FileChannel.open(lock,StandardOpenOption.CREATE,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)) {
            FileLock held;
            try {held=channel.tryLock();}catch(OverlappingFileLockException busy){held=null;}
            if(held==null)throw new ApiProblem(409,"REVIEW_SOURCE_CACHE_BUSY");
            try(var acquired=held) {
                safePath(cache);configuration(deadline);
                ensure(base,deadline);ensure(head,deadline);
                String merge=sha(comparison.get());
                ensure(merge,deadline);
                return merge;
            }
        }catch(IOException failure){throw new ApiProblem(409,"REVIEW_SOURCE_CACHE_UNAVAILABLE");}
    }
    static final class ProcessGit implements Git {
        private final String binary;
        private final Map<String,String> network;
        ProcessGit(String binary,Map<String,String> network) {this.binary=binary;this.network=Map.copyOf(network);}
        public Result run(Path path,long deadline,String...args) {
            if(System.nanoTime()>=deadline)throw new ApiProblem(409,"REVIEW_SOURCE_FETCH_TIMEOUT");
            var cmd=new ArrayList<>(List.of(binary,"--no-replace-objects","--git-dir="+path,
                "-c","core.hooksPath=/dev/null","-c","credential.helper=","-c","protocol.allow=never",
                "-c","protocol.https.allow=always","-c","http.followRedirects=false","-c","http.sslVerify=true",
                "-c","submodule.recurse=false","-c","fetch.fsckObjects=true","-c","transfer.fsckObjects=true",
                "-c","gc.auto=0","-c","maintenance.auto=false"));
            cmd.addAll(List.of(args));
            Process p=null;
            try {
                var b=new ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD);
                var env=b.environment();env.clear();env.putAll(network);
                env.put("PATH","/usr/bin:/bin");env.put("LC_ALL","C");env.put("GIT_CONFIG_NOSYSTEM","1");
                env.put("GIT_CONFIG_GLOBAL","/dev/null");env.put("GIT_TERMINAL_PROMPT","0");env.put("GIT_NO_LAZY_FETCH","1");
                env.put("GIT_ALLOW_PROTOCOL","https");
                p=b.start();p.getOutputStream().close();var running=p;
                var output=CompletableFuture.supplyAsync(()->{
                    try(var input=running.getInputStream()) {
                        byte[] bytes=input.readNBytes(8*1024*1024+1);
                        if(bytes.length>8*1024*1024){running.destroyForcibly();throw new IllegalStateException();}
                        return new String(bytes,StandardCharsets.UTF_8);
                    }catch(IOException e){throw new IllegalStateException();}
                });
                while(!p.waitFor(20,TimeUnit.MILLISECONDS)) {
                    if(System.nanoTime()>=deadline)throw new ApiProblem(409,"REVIEW_SOURCE_FETCH_TIMEOUT");
                }
                return new Result(p.exitValue(),output.get(Math.max(1,deadline-System.nanoTime()),TimeUnit.NANOSECONDS));
            }catch(InterruptedException e){Thread.currentThread().interrupt();throw new ApiProblem(409,"REVIEW_SOURCE_FETCH_INTERRUPTED");}
            catch(IOException|ExecutionException|TimeoutException e){throw new ApiProblem(409,"REVIEW_SOURCE_FETCH_FAILED");}
            finally {
                if(p!=null) {
                    // Production wrapper starts a new session whose process-group ID is this PID.
                    // Reap the entire group, including helpers that outlive the Git parent.
                    if(binary.equals("/private/pr-recovery/git-maintenance.sh")) {
                        boolean interrupted=Thread.interrupted();
                        try {
                            var cleanup=new ProcessBuilder("/private/pr-recovery/kill-git-group.sh",Long.toString(p.pid()))
                                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                            if(!cleanup.waitFor(5,TimeUnit.SECONDS) || cleanup.exitValue()!=0) {
                                Files.writeString(path.resolve("stream-agent-maintenance-blocked"),"REVIEW_SOURCE_CLEANUP_UNCONFIRMED");
                                throw new ApiProblem(409,"REVIEW_SOURCE_CLEANUP_UNCONFIRMED");
                            }
                        }catch(IOException|InterruptedException e){
                            try{Files.writeString(path.resolve("stream-agent-maintenance-blocked"),"REVIEW_SOURCE_CLEANUP_UNCONFIRMED");}catch(IOException ignored){}
                            throw new ApiProblem(409,"REVIEW_SOURCE_CLEANUP_UNCONFIRMED");
                        }
                        finally{if(interrupted)Thread.currentThread().interrupt();}
                    }
                    // Reap owned helpers before releasing the cache lock, including timeout/interruption.
                    var children=p.descendants().toList();children.forEach(ProcessHandle::destroyForcibly);p.destroyForcibly();
                    boolean interrupted=Thread.interrupted();
                    try {p.waitFor(3,TimeUnit.SECONDS);for(var c:children)try{c.onExit().get(3,TimeUnit.SECONDS);}catch(ExecutionException|TimeoutException ignored){throw new ApiProblem(409,"REVIEW_SOURCE_CLEANUP_UNCONFIRMED");}}
                    catch(InterruptedException e){interrupted=true;throw new ApiProblem(409,"REVIEW_SOURCE_CLEANUP_UNCONFIRMED");}
                    finally{if(interrupted)Thread.currentThread().interrupt();}
                }
            }
        }
    }
}
