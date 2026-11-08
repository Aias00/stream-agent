package org.streamagent.gateway.security;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.http.server.reactive.ServerHttpRequest;
import java.net.URI;
import java.util.*;

/** Explicit loopback HTTP exceptions; never trust forwarded headers or wildcard origins. */
@Component
public final class LocalLoginOrigins {
    private final Set<String> origins;
    public LocalLoginOrigins(@Value("${agent.login.local-origins:}") String configured) {
        var values=new HashSet<String>();
        for(String value:configured.split(",")) {
            value=value.strip();if(value.isEmpty())continue;var uri=URI.create(value);
            if(!"http".equals(uri.getScheme()) || !Set.of("127.0.0.1","localhost","[::1]").contains(uri.getHost()) || uri.getPort()<1 || uri.getPort()>65535 || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null || !uri.getPath().isEmpty())throw new IllegalArgumentException("local login origins require exact loopback HTTP origins with ports");
            values.add(value);
        }
        if(values.size()>8)throw new IllegalArgumentException("too many local login origins");
        origins=Set.copyOf(values);
    }
    public boolean allows(ServerHttpRequest request) {
        var origin=request.getHeaders().getOrigin();var uri=request.getURI();var peer=request.getRemoteAddress();
        return origin!=null && origins.contains(origin) && origin.equals(uri.getScheme()+"://"+uri.getRawAuthority()) && peer!=null && peer.getAddress()!=null && peer.getAddress().isLoopbackAddress();
    }
}
