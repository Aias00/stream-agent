package org.streamagent;

import org.streamagent.worker.tools.DockerSandbox;
import org.streamagent.worker.tools.SandboxSettings;
import org.streamagent.worker.tools.ToolFailure;
import org.streamagent.worker.tools.ToolRegistry;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.streamagent.infrastructure.persistence.DurableStore;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="SANDBOX_TEST_ENABLED",matches="true")
class SandboxIsolationTest {
    @TempDir Path temporary;
    static SandboxSettings settings(){return new SandboxSettings(true,"docker","python:3.12-alpine","",2000,4096,1);}
    static ToolRegistry.Invocation invocation(String call){return new ToolRegistry.Invocation(new DurableStore.Run(UUID.randomUUID().toString(),"sandbox-session","command","RUNNING","text",null,"",1,"worker",Long.MAX_VALUE),call,System.nanoTime()+TimeUnit.SECONDS.toNanos(10),"");}
    @Test void usesNonRootReadOnlyMountAndNoNetwork()throws Exception {
        var sandbox=new DockerSandbox(settings());var result=sandbox.execute("""
            import os, socket
            print('uid', os.getuid())
            assert os.getuid() == 65534
            for path in ['/etc/sandbox-escape-test', '/proc/1/mem']:
                try:
                    open(path, 'w').write('bad')
                    raise RuntimeError('unexpected writable root')
                except (PermissionError, OSError):
                    pass
            assert not os.path.exists('/var/run/docker.sock')
            assert not os.environ.get('AGENT_MODELS_API_KEY')
            assert not any(os.environ.get(name) for name in ['HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'NO_PROXY', 'FTP_PROXY', 'http_proxy', 'https_proxy', 'all_proxy', 'no_proxy', 'ftp_proxy'])
            assert os.listdir('/sys/class/net') == ['lo']
            print(6 * 7)
            """,invocation(UUID.randomUUID().toString()));
        assertEquals(0,result.get("exit_code"));assertTrue(result.get("stdout").toString().contains("42"));
    }
    @Test void boundsTimeAndOutput()throws Exception {
        var sandbox=new DockerSandbox(settings());long started=System.nanoTime();
        var timeout=assertThrows(ToolFailure.class,()->sandbox.execute("while True: pass",invocation(UUID.randomUUID().toString())));assertEquals("sandbox_timeout",timeout.code());assertTrue(System.nanoTime()-started<TimeUnit.SECONDS.toNanos(8));
        var overflow=assertThrows(ToolFailure.class,()->sandbox.execute("print('x' * 100000)",invocation(UUID.randomUUID().toString())));assertEquals("sandbox_output_limit",overflow.code());
    }
    public static class Worker {
        public static void main(String[] args)throws Exception {new DockerSandbox(new SandboxSettings(true,"docker","python:3.12-alpine","",5000,4096,1)).execute("while True: pass",invocation(args[0]));}
    }
    static boolean running(String name)throws Exception {
        var process=new ProcessBuilder("docker","inspect","--format","{{.State.Running}}",name).redirectErrorStream(true).start();assertTrue(process.waitFor(3,TimeUnit.SECONDS));return process.exitValue()==0 && new String(process.getInputStream().readAllBytes()).trim().equals("true");
    }
    @Test void containerWatchdogSurvivesWorkerSigkill()throws Exception {
        String id=UUID.randomUUID().toString(),name="stream-agent-"+id.replace("-","");
        var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Djava.io.tmpdir="+temporary,"-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),Worker.class.getName(),id).redirectErrorStream(true).redirectOutput(temporary.resolve("worker.log").toFile()).start();
        try {
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);boolean found=false;
            while(System.nanoTime()<end && process.isAlive()){if(running(name)){found=true;break;}Thread.sleep(25);}assertTrue(found,Files.readString(temporary.resolve("worker.log")));
            process.destroyForcibly();assertTrue(process.waitFor(3,TimeUnit.SECONDS));
            end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);while(running(name) && System.nanoTime()<end)Thread.sleep(100);assertFalse(running(name));
        }finally {
            if(process.isAlive())process.destroyForcibly();var cleanup=new ProcessBuilder("docker","rm","-f",name).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();cleanup.waitFor(3,TimeUnit.SECONDS);
            try(var paths=Files.walk(temporary)){paths.filter(Files::isDirectory).forEach(path->{try{Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));}catch(Exception ignored){}});}
        }
    }
}
