package org.streamagent.gateway.speech;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.*;

/** Operator-only endpoints. Publication selects a route name, never a URL or secret. */
@Component
@ConfigurationProperties(prefix = "agent.speech.streaming")
public class StreamingAsrRoutes {
    public static class Route {
        private String url = "", apiKey = "";

        public String getUrl() {
            return url;
        }

        public void setUrl(String value) {
            url = value;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String value) {
            apiKey = value;
        }
    }

    private Map<String, Route> routes = new LinkedHashMap<>();

    public Map<String, Route> getRoutes() {
        return routes;
    }

    public void setRoutes(Map<String, Route> value) {
        routes = value;
    }

    public Route require(String name) {
        var route = routes.get(name);
        if (route == null) throw new IllegalArgumentException("streaming ASR route unavailable");
        validate(route);
        return route;
    }

    @jakarta.annotation.PostConstruct
    public void validate() {
        if (routes == null || routes.size() > 64)
            throw new IllegalArgumentException("invalid streaming ASR routes");
        routes.forEach(
                (k, v) -> {
                    if (!k.matches("[a-zA-Z0-9_-]{1,64}"))
                        throw new IllegalArgumentException("invalid ASR route name");
                    validate(v);
                });
    }

    private static void validate(Route r) {
        URI u = URI.create(r.url);
        boolean local =
                Set.of("localhost", "127.0.0.1", "[::1]")
                        .contains(Objects.toString(u.getHost(), ""));
        if (u.getPort() == 0
                || u.getPort() > 65535
                || u.getHost() == null
                || !("wss".equals(u.getScheme()) || "ws".equals(u.getScheme()) && local)
                || u.getUserInfo() != null
                || u.getQuery() != null
                || u.getFragment() != null
                || r.apiKey == null
                || r.apiKey.isBlank()
                || r.apiKey.length() > 4096
                || r.apiKey.chars().anyMatch(c -> c < 33 || c > 126))
            throw new IllegalArgumentException("invalid ASR endpoint or credential");
    }
}
