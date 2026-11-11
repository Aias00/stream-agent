package org.streamagent.infrastructure.output;

import io.lettuce.core.event.connection.ConnectionActivatedEvent;
import io.lettuce.core.resource.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.data.redis.ClientResourcesBuilderCustomizer;
import org.springframework.context.annotation.*;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
public class RedisRecoveryConfiguration {
    @Bean
    public ClientResourcesBuilderCustomizer outputReconnectBounds(RedisRecoverySettings settings) {
        return builder ->
                builder.reconnectDelay(
                        Delay.exponential(
                                Duration.ofMillis(settings.reconnectMinMs()),
                                Duration.ofMillis(settings.reconnectMaxMs()),
                                2,
                                TimeUnit.MILLISECONDS));
    }

    @Bean(destroyMethod = "close")
    public RecoveryListener outputTransportRecovery(
            ClientResources resources,
            CacheAccess access,
            @Value("${agent.redis.enabled:false}") boolean enabled) {
        return new RecoveryListener(resources, access, enabled);
    }

    public static final class RecoveryListener implements AutoCloseable {
        private final reactor.core.Disposable subscription;

        RecoveryListener(ClientResources resources, CacheAccess access, boolean enabled) {
            subscription =
                    enabled
                            ? resources
                                    .eventBus()
                                    .get()
                                    .ofType(ConnectionActivatedEvent.class)
                                    .subscribe(event -> access.transportReady())
                            : null;
        }

        @Override
        public void close() {
            if (subscription != null) subscription.dispose();
        }
    }
}
