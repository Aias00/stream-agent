package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.streamagent.infrastructure.output.RedisOutputCache;

class OutputCacheScopeTest {
    @Test
    void cacheDestinationAndPrefixIsolateWorkButCredentialsDoNot() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var p = new RedisProperties();
            var redis = mock(StringRedisTemplate.class);
            java.util.function.Function<String, String> scope =
                    prefix ->
                            new RedisOutputCache(
                                            redis, true, prefix, 100, 60, f.db.getDataSource(), p)
                                    .maintenanceScope();
            String original = scope.apply("cache");
            p.setPassword("rotated");
            p.setUsername("rotated-user");
            assertEquals(original, scope.apply("cache"));
            assertNotEquals(original, scope.apply("other"));
            p.setDatabase(1);
            assertNotEquals(original, scope.apply("cache"));
            p.setDatabase(0);
            p.setPort(16379);
            assertNotEquals(original, scope.apply("cache"));
            p.setUrl("redis://alice:one@localhost:6379/0");
            String url = scope.apply("cache");
            p.setUrl("redis://bob:two@localhost:6379/0");
            assertEquals(url, scope.apply("cache"));
            p.setUrl("redis://bob:two@localhost:6379/1");
            assertNotEquals(url, scope.apply("cache"));
            verifyNoInteractions(redis);
        }
    }
}
