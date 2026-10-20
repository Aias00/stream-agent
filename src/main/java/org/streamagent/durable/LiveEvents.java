package org.streamagent.durable;

import org.springframework.stereotype.Component;
import org.streamagent.proto.ServerEvent;
import java.util.concurrent.*;
import java.util.function.Consumer;

@Component
public class LiveEvents {
    private final ConcurrentMap<String, CopyOnWriteArrayList<Consumer<ServerEvent>>> listeners = new ConcurrentHashMap<>();
    public AutoCloseable subscribe(String session, Consumer<ServerEvent> listener) {
        listeners.computeIfAbsent(session,k->new CopyOnWriteArrayList<>()).add(listener);
        return () -> listeners.computeIfPresent(session,(k,list)-> { list.remove(listener); return list.isEmpty()?null:list; });
    }
    public void publish(String session, ServerEvent event) {
        var current = listeners.get(session); if(current!=null)current.forEach(listener->listener.accept(event));
    }
}
