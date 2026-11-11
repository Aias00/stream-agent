package org.streamagent.infrastructure.output;

import org.streamagent.proto.ServerEvent;

/** Implementations must durably save immutable bytes before returning an event reference. */
public interface AudioStorage {
    ServerEvent externalize(ServerEvent event);

    ServerEvent hydrate(ServerEvent event);
}
