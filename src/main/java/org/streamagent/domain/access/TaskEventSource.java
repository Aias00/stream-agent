package org.streamagent.domain.access;

import org.streamagent.infrastructure.output.ApiEventNotifications;

import java.util.Map;

/** A durable task journal, independent of its SSE or WebSocket observer. */
public interface TaskEventSource {
    default String snapshotEvent() {
        return "task.snapshot";
    }

    ApiEventNotifications notifications();

    ApiTaskEvents.Subscription open(
            ApiAccess.Principal caller,
            String taskId,
            String lastEventId,
            boolean preview,
            int protocol,
            String consumerId);

    ApiTaskEvents.Batch read(ApiTaskEvents.Subscription subscription, long after);

    void renew(ApiTaskEvents.Subscription subscription);

    void close(ApiTaskEvents.Subscription subscription);

    Map<String, Object> consumer(
            ApiAccess.Principal caller, String taskId, String consumerId, int protocol);

    Map<String, Object> ack(
            ApiAccess.Principal caller,
            String taskId,
            String consumerId,
            String eventId,
            int protocol);
}
