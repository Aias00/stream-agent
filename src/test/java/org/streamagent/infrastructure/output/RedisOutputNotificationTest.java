package org.streamagent.infrastructure.output;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.*;
import org.streamagent.proto.ServerEvent;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.infrastructure.persistence.DurableStore;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RedisOutputNotificationTest {
    @Test void subscriberRecoversEligibilityAndRemovesListenersOnClose()throws Exception {
        String supplied=System.getenv("REDIS_TEST_PORT");
        org.junit.jupiter.api.Assumptions.assumeTrue(supplied!=null,"requires isolated test Redis");
        var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(supplied));factory.afterPropertiesSet();factory.start();
        var redis=new StringRedisTemplate(factory);String session=UUID.randomUUID().toString();
        var cache=spy(new RedisOutputCache(redis,true,"listener-"+UUID.randomUUID(),100,60));
        try(var subscriber=new RedisOutputNotifications(cache,redis,new DeploymentSettings("runtime"),true,null)) {
            var notices=new LinkedBlockingQueue<Long>();var registration=subscriber.subscribe((id,seq)->{if(id.equals(session))notices.add(seq);});
            subscriber.start();subscriber.probe();
            long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(!subscriber.notificationsActive() && System.nanoTime()<deadline)Thread.sleep(10);
            assertTrue(subscriber.available());
            var event=ServerEvent.newBuilder().setType("text.delta").setSessionId(session).setServerSeq(1).setText("first").build();
            cache.put(event);assertEquals(1L,notices.poll(3,TimeUnit.SECONDS));
            ((RedisMessageListenerContainer)ReflectionTestUtils.getField(subscriber,"container")).stop();
            assertFalse(subscriber.available());subscriber.probe();
            deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
            while(!subscriber.available() && System.nanoTime()<deadline)Thread.sleep(10);
            assertTrue(subscriber.available());
            doThrow(new IllegalStateException("test Redis outage")).when(cache).checkAvailable();subscriber.probe();
            assertFalse(subscriber.available());assertThrows(RedisOutputNotifications.Unavailable.class,subscriber::requireAvailable);
            doCallRealMethod().when(cache).checkAvailable();subscriber.probe();assertTrue(subscriber.available());
            registration.close();cache.put(event.toBuilder().setServerSeq(2).build());assertNull(notices.poll(150,TimeUnit.MILLISECONDS));
            redis.delete(cache.key(session));
        }finally{factory.destroy();}
    }
    @Test void requiredRedisExceptionsDoNotTriggerSqlFallbackButMissingEntriesCanRecover() {
        var cache=mock(RedisOutputCache.class);when(cache.enabled()).thenReturn(true);
        var store=mock(DurableStore.class);var notifications=mock(RedisOutputNotifications.class);when(notifications.required()).thenReturn(true);
        var log=new OutputLog(store,cache,0,64,128,mock(OutputMaintenance.class),new OutputReadAdmission(new OutputResilienceSettings()),mock(ProjectionRate.class),mock(ActiveProjection.class));
        ReflectionTestUtils.setField(log,"notifications",notifications);
        when(cache.read("session",0,1)).thenThrow(new IllegalStateException("Redis down"));
        assertThrows(RedisOutputNotifications.Unavailable.class,()->log.read("session",0,1,1));
        verifyNoInteractions(store);verify(notifications).unavailable();
        doReturn(List.of()).when(cache).read("session",0,1);
        var event=ServerEvent.newBuilder().setServerSeq(1).build();when(store.events("session",0,1)).thenReturn(List.of(event));
        assertEquals(List.of(event),log.read("session",0,1,1));
        clearInvocations(store,notifications);
        doThrow(mock(CacheAccess.Unavailable.class)).when(cache).read("session",0,1);
        assertThrows(OutputReadAdmission.Deferred.class,()->log.read("session",0,1,1));
        verifyNoInteractions(store);verify(notifications,never()).unavailable();
    }
    @Test void requiredDeliveryCannotBeConfiguredWithRedisDisabled() {
        var cache=mock(RedisOutputCache.class);
        assertThrows(IllegalArgumentException.class,()->new RedisOutputNotifications(cache,mock(StringRedisTemplate.class),new DeploymentSettings("all"),true,null));
    }
    @Test void streamWritePublishesOnlyAfterReadableAndDuplicateWritesDoNotNotify()throws Exception {
        String supplied=System.getenv("REDIS_TEST_PORT");
        org.junit.jupiter.api.Assumptions.assumeTrue(supplied!=null,"requires isolated test Redis");
        var factory=new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(supplied));factory.afterPropertiesSet();factory.start();
        var redis=new StringRedisTemplate(factory);String prefix="notifications-"+UUID.randomUUID(),session=UUID.randomUUID().toString();
        var cache=new RedisOutputCache(redis,true,prefix,100,60);
        var notices=new LinkedBlockingQueue<String>();var visible=new LinkedBlockingQueue<List<ServerEvent>>();
        var listener=new RedisMessageListenerContainer();listener.setConnectionFactory(factory);
        listener.addMessageListener((message,pattern)->{visible.add(cache.read(session,0,10));notices.add(new String(message.getBody(),java.nio.charset.StandardCharsets.UTF_8));},new ChannelTopic(cache.notificationChannel()));
        listener.afterPropertiesSet();listener.start();
        try {
            var event=ServerEvent.newBuilder().setType("text.delta").setSessionId(session).setServerSeq(1).setText("hello").build();
            cache.put(event);
            assertEquals(session+":1",notices.poll(3,TimeUnit.SECONDS));
            assertEquals(List.of(event),visible.poll(3,TimeUnit.SECONDS));
            cache.put(event);assertNull(notices.poll(150,TimeUnit.MILLISECONDS));
        }finally{listener.destroy();redis.delete(cache.key(session));factory.destroy();}
    }
}
