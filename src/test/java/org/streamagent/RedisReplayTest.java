package org.streamagent;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.streamagent.output.*;
import java.net.ServerSocket;
import java.nio.file.*;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class RedisReplayTest {
    @TempDir Path directory;
    @Test void rebuildsStreamsAndFallsBackOnCacheGapsAndOutage()throws Exception {
        Process server=null;var supplied=System.getenv("REDIS_TEST_PORT");int port;
        if(supplied==null){
            try(var socket=new ServerSocket(0)){port=socket.getLocalPort();}
            String binary=Files.isExecutable(Path.of("/opt/homebrew/bin/redis-server"))?"/opt/homebrew/bin/redis-server":"redis-server";
            server=new ProcessBuilder(binary,"--bind","127.0.0.1","--port",Integer.toString(port),"--save","","--appendonly","no","--dir",directory.toString()).redirectErrorStream(true).redirectOutput(directory.resolve("redis.log").toFile()).start();
        }else port=Integer.parseInt(supplied);
        var connection=new LettuceConnectionFactory("127.0.0.1",port);connection.setTimeout(200);connection.afterPropertiesSet();connection.start();
        var redis=new StringRedisTemplate(connection);
        try(var f=new DurableStoreTest.Fixture("h2")){
            boolean ready=false;for(int i=0;i<30;i++)try{connection.getConnection().ping();ready=true;break;}catch(Exception ex){Thread.sleep(100);}assertTrue(ready);
            var cache=new RedisOutputCache(redis,true,"test-"+UUID.randomUUID(),2,3600);var log=new OutputLog(f.store,cache,0);
            var b=DurableStoreTest.bind(f.store);String id=f.store.accept(b,DurableStoreTest.command(1,"redis")).runId();var run=f.store.claim(id,"node",10000);
            for(int i=0;i<5;i++)f.store.output(run,org.streamagent.proto.ServerEvent.newBuilder().setType("text.delta").setText("part"+i).build());f.store.complete(run,"whole");
            var expected=f.store.events(b.sessionId(),0,100);
            assertEquals(expected,log.read(b.sessionId(),0,100));log.project();assertEquals(expected,cache.read(b.sessionId(),0,100));
            // A second gateway instance reads the same shared stream and database.
            assertEquals(expected,new OutputLog(f.store,new RedisOutputCache(redis,true,cache.key(b.sessionId()).split(":session:")[0],2,3600),0).read(b.sessionId(),0,100));
            redis.opsForStream().delete(cache.key(b.sessionId()),"3-0");assertEquals(expected,log.read(b.sessionId(),0,100));
            redis.delete(cache.key(b.sessionId()));log.project();assertEquals(expected,cache.read(b.sessionId(),0,100));
            redis.expire(cache.key(b.sessionId()),java.time.Duration.ofMillis(20));Thread.sleep(40);assertEquals(expected,log.read(b.sessionId(),0,100));
            redis.opsForStream().add(org.springframework.data.redis.connection.stream.StreamRecords.newRecord().in(cache.key(b.sessionId())).ofMap(java.util.Map.of("payload",java.util.Base64.getEncoder().encodeToString(expected.getFirst().toByteArray()),"sha256","corrupt")).withId(org.springframework.data.redis.connection.stream.RecordId.of("1-0")));
            assertEquals(expected,log.read(b.sessionId(),0,100));redis.delete(cache.key(b.sessionId()));
            if(server!=null){server.destroyForcibly();assertTrue(server.waitFor(5,TimeUnit.SECONDS));assertEquals(expected,log.read(b.sessionId(),0,100));}
            else {
                var dead=new LettuceConnectionFactory("127.0.0.1",1);dead.setTimeout(100);dead.afterPropertiesSet();dead.start();
                try{assertEquals(expected,new OutputLog(f.store,new RedisOutputCache(new StringRedisTemplate(dead),true,"offline",100,3600),0).read(b.sessionId(),0,100));}finally{dead.destroy();}
            }
        }finally{connection.destroy();if(server!=null&&server.isAlive())server.destroyForcibly();}
    }
}
