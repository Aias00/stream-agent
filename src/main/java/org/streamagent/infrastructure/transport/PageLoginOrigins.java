package org.streamagent.infrastructure.transport;

import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;

/** Login is available at the page's own origin; forwarded headers are not trusted. */
public final class PageLoginOrigins {
    private PageLoginOrigins() {}

    public static boolean matches(ServerHttpRequest request) {
        var uri = request.getURI();
        var origins = request.getHeaders().get(HttpHeaders.ORIGIN);
        return ("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                && uri.getHost() != null
                && uri.getUserInfo() == null
                && origins != null
                && origins.size() == 1
                && origins.getFirst().equals(uri.getScheme() + "://" + uri.getRawAuthority());
    }

    public static boolean http(ServerHttpRequest request) {
        return "http".equals(request.getURI().getScheme()) && matches(request);
    }
}
