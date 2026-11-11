package org.streamagent.infrastructure.transport;

import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;

import java.net.URI;
import java.util.*;

/** Exact, explicitly configured same-origin HTTP exceptions requiring a real loopback peer. */
public final class LoopbackOrigins {
    private final Set<String> origins;
    private final Set<String> tailscaleOrigins;

    public LoopbackOrigins(String configured) {
        this(configured, "");
    }

    public LoopbackOrigins(String configured, String tailscaleConfigured) {
        var values = new HashSet<String>();
        for (String value : configured.split(",")) {
            value = value.strip();
            if (value.isEmpty()) continue;
            var uri = URI.create(value);
            if (!"http".equals(uri.getScheme())
                    || uri.getHost() == null
                    || !Set.of("127.0.0.1", "localhost", "[::1]").contains(uri.getHost())
                    || uri.getPort() < 1
                    || uri.getPort() > 65535
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || !uri.getPath().isEmpty())
                throw new IllegalArgumentException(
                        "loopback origins require exact HTTP origins with ports");
            values.add(value);
        }
        if (values.size() > 8) throw new IllegalArgumentException("too many loopback origins");
        origins = Set.copyOf(values);
        var tail = new HashSet<String>();
        for (String value : tailscaleConfigured.split(",")) {
            value = value.strip();
            if (value.isEmpty()) continue;
            var uri = URI.create(value);
            if (!"http".equals(uri.getScheme())
                    || !tailscaleIp(uri.getHost())
                    || uri.getPort() < 1
                    || uri.getPort() > 65535
                    || uri.getUserInfo() != null
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || !uri.getPath().isEmpty())
                throw new IllegalArgumentException(
                        "Tailscale origins require exact HTTP IPv4 origins with ports");
            tail.add(value);
        }
        if (tail.size() > 8) throw new IllegalArgumentException("too many Tailscale origins");
        tailscaleOrigins = Set.copyOf(tail);
    }

    private static boolean tailscaleIp(String host) {
        if (host == null
                || !host.matches(
                        "100\\.(?:0|[1-9][0-9]{0,2})\\.(?:0|[1-9][0-9]{0,2})\\.(?:0|[1-9][0-9]{0,2})"))
            return false;
        var parts = host.split("\\.");
        int second = Integer.parseInt(parts[1]);
        return second >= 64
                && second <= 127
                && Integer.parseInt(parts[2]) <= 255
                && Integer.parseInt(parts[3]) <= 255;
    }

    public boolean allows(ServerHttpRequest request) {
        var values = request.getHeaders().get(HttpHeaders.ORIGIN);
        var uri = request.getURI();
        var peer = request.getRemoteAddress();
        if (values == null
                || values.size() != 1
                || !values.getFirst().equals(uri.getScheme() + "://" + uri.getRawAuthority())
                || peer == null
                || peer.getAddress() == null) return false;
        boolean loopback = peer.getAddress().isLoopbackAddress();
        return origins.contains(values.getFirst()) && loopback
                || tailscaleOrigins.contains(values.getFirst())
                        && (loopback || tailscaleIp(peer.getAddress().getHostAddress()));
    }
}
