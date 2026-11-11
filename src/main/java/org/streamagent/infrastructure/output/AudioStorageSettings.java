package org.streamagent.infrastructure.output;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.util.Set;

@ConfigurationProperties("agent.audio.storage")
public record AudioStorageSettings(
        @DefaultValue("local") String backend,
        @DefaultValue("") String bucket,
        @DefaultValue("us-east-1") String region,
        @DefaultValue("") String endpoint,
        @DefaultValue("audio/") String prefix,
        @DefaultValue("false") boolean pathStyle,
        @DefaultValue("16") int maxConcurrent,
        @DefaultValue("4194304") int maxBlobBytes,
        @DefaultValue("5000") long callTimeoutMs,
        @DefaultValue("2000") long attemptTimeoutMs,
        @DefaultValue("1000") long connectTimeoutMs) {
    public AudioStorageSettings {
        if (!Set.of("local", "s3").contains(backend)
                || maxConcurrent < 1
                || maxConcurrent > 256
                || maxBlobBytes < 4800
                || maxBlobBytes > 16777216
                || callTimeoutMs < 100
                || callTimeoutMs > 60000
                || attemptTimeoutMs < 50
                || attemptTimeoutMs >= callTimeoutMs
                || connectTimeoutMs < 10
                || connectTimeoutMs > attemptTimeoutMs)
            throw new IllegalArgumentException("invalid audio storage limits");
        if (!region.matches("[a-z0-9-]{1,64}")
                || !prefix.matches("[A-Za-z0-9][A-Za-z0-9/_-]{0,199}/")
                || prefix.contains("//"))
            throw new IllegalArgumentException("invalid audio storage namespace");
        if (backend.equals("s3")
                && (!bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")
                        || bucket.contains("..")
                        || bucket.matches("[0-9.]+")))
            throw new IllegalArgumentException("audio S3 bucket required");
        if (!endpoint.isEmpty()) {
            URI uri;
            try {
                uri = URI.create(endpoint);
            } catch (Exception ex) {
                throw new IllegalArgumentException("invalid audio S3 endpoint");
            }
            boolean local =
                    Set.of("localhost", "127.0.0.1", "[::1]")
                            .contains(uri.getHost() == null ? "" : uri.getHost());
            if (uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))
                    || !("https".equals(uri.getScheme())
                            || local && "http".equals(uri.getScheme())))
                throw new IllegalArgumentException(
                        "HTTPS audio S3 endpoint required except loopback tests");
        }
    }
}
