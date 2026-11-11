package org.streamagent.infrastructure.output;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.streamagent.proto.ServerEvent;

import java.util.*;

@Component
public class RedisOutputCache {
    private final StringRedisTemplate redis;
    private final boolean enabled;
    private final String prefix;
    private final long entries, ttl;
    private static final DefaultRedisScript<Long> PUT =
            new DefaultRedisScript<>(
                    """
                    local last=redis.call('XREVRANGE',KEYS[1],'+','-','COUNT',1)
                    if #last>0 then
                      local previous=string.match(last[1][1],'^(%d+)')
                      local incoming=ARGV[1]
                      if #previous>#incoming or (#previous==#incoming and previous>=incoming) then return 0 end
                    end
                    redis.call('XADD',KEYS[1],'MAXLEN','~',ARGV[3],ARGV[1]..'-0','payload',ARGV[2],'sha256',ARGV[5])
                    redis.call('EXPIRE',KEYS[1],ARGV[4])
                    redis.call('PUBLISH',ARGV[6],ARGV[7])
                    return 1
                    """,
                    Long.class);
    private CacheAccess access = new CacheAccess(new OutputResilienceSettings());

    @org.springframework.beans.factory.annotation.Autowired
    public RedisOutputCache(
            StringRedisTemplate redis,
            @Value("${agent.redis.enabled:false}") boolean enabled,
            @Value("${agent.redis.prefix:stream-agent}") String prefix,
            @Value("${agent.redis.cache-entries:10000}") long entries,
            @Value("${agent.redis.cache-ttl-seconds:86400}") long ttl,
            javax.sql.DataSource source,
            org.springframework.boot.autoconfigure.data.redis.RedisProperties properties,
            CacheAccess access) {
        this(redis, enabled, prefix, entries, ttl, source, properties);
        this.access = access;
    }

    public RedisOutputCache(
            StringRedisTemplate redis,
            @Value("${agent.redis.enabled:false}") boolean enabled,
            @Value("${agent.redis.prefix:stream-agent}") String prefix,
            @Value("${agent.redis.cache-entries:10000}") long entries,
            @Value("${agent.redis.cache-ttl-seconds:86400}") long ttl,
            javax.sql.DataSource source,
            org.springframework.boot.autoconfigure.data.redis.RedisProperties properties) {
        this(redis, enabled, prefix, entries, ttl, source);
        endpoint = endpoint(properties);
    }

    private String endpoint = "manual";

    public String maintenanceScope() {
        return hash((endpoint + "\n" + prefix).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String endpoint(
            org.springframework.boot.autoconfigure.data.redis.RedisProperties p) {
        if (p.getSentinel() != null)
            return "sentinel:"
                    + p.getSentinel().getMaster()
                    + ":"
                    + new TreeSet<>(p.getSentinel().getNodes())
                    + ":"
                    + p.getDatabase();
        if (p.getCluster() != null) return "cluster:" + new TreeSet<>(p.getCluster().getNodes());
        if (p.getUrl() != null && !p.getUrl().isBlank())
            try {
                var uri = java.net.URI.create(p.getUrl());
                return "standalone:"
                        + uri.getHost()
                        + ":"
                        + (uri.getPort() < 0 ? 6379 : uri.getPort())
                        + ":"
                        + (uri.getPath() == null || uri.getPath().isEmpty()
                                ? "0"
                                : uri.getPath().substring(1))
                        + ":configured-db:"
                        + p.getDatabase();
            } catch (RuntimeException ex) {
                throw new IllegalArgumentException("invalid Redis endpoint");
            }
        return "standalone:" + p.getHost() + ":" + p.getPort() + ":" + p.getDatabase();
    }

    public RedisOutputCache(
            StringRedisTemplate redis,
            @Value("${agent.redis.enabled:false}") boolean enabled,
            @Value("${agent.redis.prefix:stream-agent}") String prefix,
            @Value("${agent.redis.cache-entries:10000}") long entries,
            @Value("${agent.redis.cache-ttl-seconds:86400}") long ttl,
            javax.sql.DataSource source) {
        this(
                redis,
                enabled,
                org.streamagent.infrastructure.recovery.RecoveryState.cacheNamespace(
                        source, prefix),
                entries,
                ttl);
    }

    public RedisOutputCache(
            StringRedisTemplate redis,
            @Value("${agent.redis.enabled:false}") boolean enabled,
            @Value("${agent.redis.prefix:stream-agent}") String prefix,
            @Value("${agent.redis.cache-entries:10000}") long entries,
            @Value("${agent.redis.cache-ttl-seconds:86400}") long ttl) {
        this.redis = redis;
        this.enabled = enabled;
        this.prefix = prefix;
        this.entries = entries;
        this.ttl = ttl;
        if (enabled && (entries < 1 || ttl < 1 || prefix.isBlank()))
            throw new IllegalArgumentException("invalid Redis cache limits");
    }

    private static String hash(byte[] bytes) {
        try {
            return HexFormat.of()
                    .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    public boolean projectionPaused() {
        return access.projectionPaused();
    }

    public boolean enabled() {
        return enabled;
    }

    public String key(String session) {
        return prefix + ":session:" + session;
    }

    public String notificationChannel() {
        return prefix
                + ":output-ready:"
                + hash(endpoint.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public void checkAvailable() {
        // One bounded health probe per process, independent of a saturated data-read bulkhead.
        String pong =
                redis.execute(
                        (org.springframework.data.redis.core.RedisCallback<String>)
                                connection -> connection.ping());
        if (!"PONG".equals(pong)) throw new IllegalStateException("output Redis unavailable");
    }

    public void put(ServerEvent event) {
        access.call(
                () ->
                        redis.execute(
                                PUT,
                                List.of(key(event.getSessionId())),
                                Long.toString(event.getServerSeq()),
                                Base64.getEncoder().encodeToString(event.toByteArray()),
                                Long.toString(entries),
                                Long.toString(ttl),
                                hash(event.toByteArray()),
                                notificationChannel(),
                                event.getSessionId() + ":" + event.getServerSeq()));
    }

    public long last(String session) {
        var result =
                access.call(
                        () ->
                                redis.opsForStream()
                                        .reverseRange(
                                                key(session),
                                                Range.unbounded(),
                                                Limit.limit().count(1)));
        return result == null || result.isEmpty()
                ? 0
                : Long.parseLong(result.getFirst().getId().getValue().split("-")[0]);
    }

    public List<ServerEvent> read(String session, long after, int count) {
        var records =
                access.call(
                        () ->
                                redis.opsForStream()
                                        .read(
                                                StreamReadOptions.empty().count(count),
                                                StreamOffset.create(
                                                        key(session),
                                                        ReadOffset.from(after + "-0"))));
        if (records == null) return List.of();
        var result = new ArrayList<ServerEvent>();
        long expected = after + 1;
        for (var record : records) {
            try {
                byte[] bytes =
                        Base64.getDecoder().decode(record.getValue().get("payload").toString());
                if (!hash(bytes).equals(record.getValue().get("sha256"))) return List.of();
                var event = ServerEvent.parseFrom(bytes);
                if (event.getServerSeq() != expected++
                        || !event.getSessionId().equals(session)
                        || !record.getId().getValue().equals(event.getServerSeq() + "-0"))
                    return List.of();
                result.add(event);
            } catch (Exception ex) {
                return List.of();
            }
        }
        return result;
    }
}
