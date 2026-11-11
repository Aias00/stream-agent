package org.streamagent.worker.model;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/** Operator-owned limits. Bucket names describe shared quotas, never credentials or endpoints. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
@ConfigurationProperties("agent.models.capacity")
public class ModelCapacitySettings {
    public static class Bucket {
        private int maxConcurrent = 32;
        private long requestsPerMinute = 0, tokensPerMinute = 0;

        public int getMaxConcurrent() {
            return maxConcurrent;
        }

        public void setMaxConcurrent(int value) {
            maxConcurrent = value;
        }

        public long getRequestsPerMinute() {
            return requestsPerMinute;
        }

        public void setRequestsPerMinute(long value) {
            requestsPerMinute = value;
        }

        public long getTokensPerMinute() {
            return tokensPerMinute;
        }

        public void setTokensPerMinute(long value) {
            tokensPerMinute = value;
        }

        private void validate() {
            if (maxConcurrent < 1
                    || maxConcurrent > 1024
                    || requestsPerMinute < 0
                    || requestsPerMinute > 1000000000L
                    || tokensPerMinute < 0
                    || tokensPerMinute > 1000000000000L)
                throw new IllegalArgumentException("invalid model capacity bucket limits");
        }
    }

    private boolean enabled = false;
    private int maxCallSeconds = 120;
    private long expiryGraceMs = 5000;
    private Map<String, Bucket> buckets = new LinkedHashMap<>(Map.of("default", new Bucket()));

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean value) {
        enabled = value;
    }

    public int getMaxCallSeconds() {
        return maxCallSeconds;
    }

    public void setMaxCallSeconds(int value) {
        maxCallSeconds = value;
    }

    public long getExpiryGraceMs() {
        return expiryGraceMs;
    }

    public void setExpiryGraceMs(long value) {
        expiryGraceMs = value;
    }

    public Map<String, Bucket> getBuckets() {
        return buckets;
    }

    public void setBuckets(Map<String, Bucket> value) {
        buckets = value;
    }

    @jakarta.annotation.PostConstruct
    public void validate() {
        if (maxCallSeconds < 1
                || maxCallSeconds > 3600
                || expiryGraceMs < 1000
                || expiryGraceMs > 60000)
            throw new IllegalArgumentException("invalid model capacity lease settings");
        if (buckets == null || buckets.isEmpty() || buckets.size() > 32)
            throw new IllegalArgumentException("invalid model capacity buckets");
        buckets.forEach(
                (name, bucket) -> {
                    if (name == null || !name.matches("[a-z0-9_-]{1,64}") || bucket == null)
                        throw new IllegalArgumentException("invalid model capacity bucket");
                    bucket.validate();
                });
    }
}
