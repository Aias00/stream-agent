package org.streamagent.infrastructure.output;

import io.lettuce.core.event.connection.ConnectionActivatedEvent;
import io.lettuce.core.resource.*;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisTransportRecoveryTest {
    @Test void eventSubscriptionWakesOnlyEnabledCacheAndIsDisposedOnClose()throws Exception {
        var resources=DefaultClientResources.builder().ioThreadPoolSize(2).computationThreadPoolSize(2).build();var access=mock(CacheAccess.class);
        var event=new ConnectionActivatedEvent(new InetSocketAddress("127.0.0.1",1),new InetSocketAddress("127.0.0.1",2));
        try {
            var configuration=new RedisRecoveryConfiguration();
            try(var listener=configuration.outputTransportRecovery(resources,access,true)) {resources.eventBus().publish(event);verify(access,timeout(3000)).transportReady();}
            resources.eventBus().publish(event);Thread.sleep(100);verify(access,times(1)).transportReady();
            try(var disabled=configuration.outputTransportRecovery(resources,access,false)){resources.eventBus().publish(event);Thread.sleep(100);verify(access,times(1)).transportReady();}
        }finally{resources.shutdown().get(5,TimeUnit.SECONDS);}
    }
    @Test void configuredWatchdogDelayStaysWithinBounds()throws Exception {
        var builder=ClientResources.builder();new RedisRecoveryConfiguration().outputReconnectBounds(new RedisRecoverySettings(50,750)).customize(builder);var resources=builder.build();
        try{for(long attempt:new long[]{0,1,5,10,30}){long delay=resources.reconnectDelay().createDelay(attempt).toMillis();assertTrue(delay>=50 && delay<=750);}}
        finally{resources.shutdown().get(5,TimeUnit.SECONDS);}
    }
}
