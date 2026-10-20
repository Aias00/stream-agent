package org.streamagent.output;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.durable.DurableStore;
import org.streamagent.proto.ServerEvent;
import java.util.List;

@Component
public class OutputLog {
    private final DurableStore store;
    private final RedisOutputCache cache;
    private final long retention;
    private boolean projector=true;
    @org.springframework.beans.factory.annotation.Autowired
    public OutputLog(DurableStore store,RedisOutputCache cache,@Value("${agent.output.retention-ms:0}")long retention,org.streamagent.deployment.DeploymentSettings deployment){this(store,cache,retention);projector=deployment.enabled("worker");}
    public OutputLog(DurableStore store,RedisOutputCache cache,long retention){this.store=store;this.cache=cache;this.retention=retention;}
    public List<ServerEvent> read(String session,long after,int count){
        if(cache.enabled())try{
            var result=cache.read(session,after,count);
            long target=Math.min(count,Math.max(0,store.highWater(session)-after));
            if(result.size()==target)return result;
        }catch(RuntimeException ignored){}
        return store.events(session,after,count);
    }
    @Scheduled(fixedDelay=100) public void project(){
        if(!projector || !cache.enabled())return;
        try{for(String session:store.sessions())for(var event:store.events(session,cache.last(session),128))cache.put(event);}
        catch(RuntimeException ignored){/* Redis is a replaceable cache; the next pass retries from its current tail. */}
    }
    @Scheduled(fixedDelay=60000) public void cleanup(){if(projector && retention>0)for(String session:store.sessions())store.trim(session,retention);}
}
