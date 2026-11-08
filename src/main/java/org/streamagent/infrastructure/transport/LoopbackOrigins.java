package org.streamagent.infrastructure.transport;

import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import java.net.URI;
import java.util.*;

/** Exact, explicitly configured same-origin HTTP exceptions requiring a real loopback peer. */
public final class LoopbackOrigins {
    private final Set<String> origins;
    public LoopbackOrigins(String configured) {
        var values=new HashSet<String>();
        for(String value:configured.split(",")) {
            value=value.strip();if(value.isEmpty())continue;var uri=URI.create(value);
            if(!"http".equals(uri.getScheme()) || uri.getHost()==null || !Set.of("127.0.0.1","localhost","[::1]").contains(uri.getHost()) || uri.getPort()<1 || uri.getPort()>65535 || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null || !uri.getPath().isEmpty())throw new IllegalArgumentException("loopback origins require exact HTTP origins with ports");
            values.add(value);
        }
        if(values.size()>8)throw new IllegalArgumentException("too many loopback origins");origins=Set.copyOf(values);
    }
    public boolean allows(ServerHttpRequest request) {
        var values=request.getHeaders().get(HttpHeaders.ORIGIN);var uri=request.getURI();var peer=request.getRemoteAddress();
        return values!=null && values.size()==1 && origins.contains(values.getFirst()) && values.getFirst().equals(uri.getScheme()+"://"+uri.getRawAuthority()) && peer!=null && peer.getAddress()!=null && peer.getAddress().isLoopbackAddress();
    }
}
