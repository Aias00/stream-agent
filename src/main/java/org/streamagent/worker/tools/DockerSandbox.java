package org.streamagent.worker.tools;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** No host-code fallback or host mounts. The CLI may target a dedicated remote TLS daemon. */
public final class DockerSandbox {
    // Trusted non-dumpable PID 1 supervises both input and the child; never exec user code in PID 1.
    private static final String SUPERVISOR="""
        import ctypes, os, signal, subprocess, sys
        if ctypes.CDLL(None).prctl(4, 0, 0, 0, 0) != 0:
            os._exit(125)
        signal.signal(signal.SIGALRM, lambda *args: os._exit(124))
        signal.setitimer(signal.ITIMER_REAL, float(sys.argv[1]))
        source = sys.stdin.buffer.read(16385)
        if len(source) > 16384:
            os._exit(125)
        os.mkdir('/tmp/workspace', 0o700)
        with open('/tmp/workspace/main.py', 'wb') as file:
            file.write(source)
        child = subprocess.Popen([sys.executable, '-I', '-B', '/tmp/workspace/main.py'], cwd='/tmp/workspace')
        status = child.wait()
        os._exit(status if 0 <= status < 124 else 1)
        """;
    private final SandboxSettings settings;
    private final Semaphore permits;
    public DockerSandbox(SandboxSettings settings){this.settings=settings;permits=new Semaphore(settings.maxConcurrent());}
    public Map<String,Object> execute(String code,ToolRegistry.Invocation context)throws Exception {
        if(!settings.enabled())throw new ToolFailure("sandbox_disabled",false);
        if(code==null || code.isBlank() || code.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>16384)throw new ToolFailure("sandbox_input_limit",false);
        context.checkActive();
        if(!permits.tryAcquire())throw new ToolFailure("sandbox_busy",false);
        Process process=null;String name="stream-agent-"+context.callId().replace("-","");
        if(!name.matches("stream-agent-[a-fA-F0-9]{32}")){permits.release();throw new ToolFailure("sandbox_invalid_identity",false);}
        var readers=Executors.newVirtualThreadPerTaskExecutor();
        try {
            long duration=Math.min(settings.timeoutMs(),context.remainingMs());
            var command=new ArrayList<>(List.of(settings.dockerBinary(),"run","--interactive","--rm","--name",name,"--label","stream-agent.sandbox=1","--network","none","--read-only","--pids-limit","64","--memory","128m","--memory-swap","128m","--cpus","0.5","--user","65534:65534","--cap-drop","ALL","--security-opt","no-new-privileges:true","--log-driver","none","--tmpfs","/tmp:rw,noexec,nosuid,size=16m","--workdir","/tmp"));
            for(String variable:List.of("HTTP_PROXY","HTTPS_PROXY","ALL_PROXY","NO_PROXY","FTP_PROXY","http_proxy","https_proxy","all_proxy","no_proxy","ftp_proxy"))command.addAll(List.of("--env",variable+"="));
            command.addAll(List.of("--env","HOME=/tmp"));
            if(!settings.runtime().isBlank())command.addAll(List.of("--runtime",settings.runtime()));
            command.addAll(List.of(settings.image(),"python","-I","-B","-c",SUPERVISOR,String.valueOf(duration/1000.0)));
            try{process=new ProcessBuilder(command).redirectErrorStream(true).start();}catch(IOException ex){throw new ToolFailure("sandbox_backend_unavailable",false);}
            var child=process;var overflow=new AtomicBoolean();
            Future<?> input=readers.submit(()->{try(var stream=child.getOutputStream()){stream.write(code.getBytes(java.nio.charset.StandardCharsets.UTF_8));}catch(IOException ex){throw new java.io.UncheckedIOException(ex);}});
            Future<byte[]> output=readers.submit(()-> {
                var bytes=new ByteArrayOutputStream();try(var stream=child.getInputStream()) {
                    byte[] buffer=new byte[1024];int count;
                    while((count=stream.read(buffer))>=0){if(bytes.size()+count>settings.maxOutputBytes()){overflow.set(true);break;}bytes.write(buffer,0,count);}
                }return bytes.toByteArray();
            });
            long deadline=System.nanoTime()+TimeUnit.MILLISECONDS.toNanos(duration+500);
            while(process.isAlive() && !overflow.get() && System.nanoTime()<deadline)process.waitFor(25,TimeUnit.MILLISECONDS);
            if(overflow.get())throw new ToolFailure("sandbox_output_limit",false);
            if(process.isAlive())throw new ToolFailure("sandbox_timeout",false);
            int status=process.exitValue();
            if(status==124 || status==137)throw new ToolFailure("sandbox_timeout",false);
            if(status>=125)throw new ToolFailure("sandbox_backend_failed",false);
            input.get(1,TimeUnit.SECONDS);byte[] bytes=output.get(1,TimeUnit.SECONDS);if(overflow.get())throw new ToolFailure("sandbox_output_limit",false);
            return Map.of("exit_code",status,"stdout",new String(bytes,java.nio.charset.StandardCharsets.UTF_8),"isolated",true);
        }finally {
            if(process!=null && process.isAlive()){process.destroyForcibly();process.waitFor(2,TimeUnit.SECONDS);}
            try {
                var cleanup=new ProcessBuilder(settings.dockerBinary(),"rm","-f",name).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if(!cleanup.waitFor(2,TimeUnit.SECONDS))cleanup.destroyForcibly();
            }catch(IOException ignored){}
            readers.shutdownNow();permits.release();
        }
    }
}
