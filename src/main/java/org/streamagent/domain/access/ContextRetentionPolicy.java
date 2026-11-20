package org.streamagent.domain.access;

import java.util.*;

/** Explicit client opt-in supplied by trusted deployment code, never API input or DB scripts. */
public record ContextRetentionPolicy(
        String client,
        long createdAfter,
        long orphanMs,
        long successMs,
        long failureMs,
        long cancelMs,
        Set<String> usageProviders) {
    public ContextRetentionPolicy {
        if (client == null || !client.matches("[a-zA-Z0-9_-]{1,64}") || createdAfter < 0)
            throw new IllegalArgumentException("invalid retention cohort");
        for (long v : new long[] {orphanMs, successMs, failureMs, cancelMs})
            if (v != 0 && (v < 1000 || v > 31536000000L))
                throw new IllegalArgumentException("invalid retention grace");
        usageProviders = Set.copyOf(usageProviders);
        if (usageProviders.size() > 16
                || usageProviders.stream().anyMatch(p -> !p.matches("[a-z][a-z0-9.-]{0,63}")))
            throw new IllegalArgumentException("invalid retention providers");
    }

    public interface Provider {
        Collection<ContextRetentionPolicy> policies();
    }

    public boolean enabled() {
        return orphanMs > 0 || successMs > 0 || failureMs > 0 || cancelMs > 0;
    }

    public long window(ContextResourceUsage.Proof p) {
        if (p.refs() == 0) return orphanMs;
        if (p.outcomes() == 0) return 0;
        long window = 0;
        for (int bit : new int[] {1, 2, 4})
            if ((p.outcomes() & bit) != 0) {
                long v =
                        switch (bit) {
                            case 1 -> successMs;
                            case 2 -> failureMs;
                            default -> cancelMs;
                        };
                if (v == 0) return 0;
                window = Math.max(window, v);
            }
        return window;
    }
}
