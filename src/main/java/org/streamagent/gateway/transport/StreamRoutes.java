package org.streamagent.gateway.transport;

import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.net.URI;

/** Match the same decoded path segments and matrix parameters as Spring WebFlux routing. */
public final class StreamRoutes {
    private static final PathPattern CONVERSATION_WS =
            PathPatternParser.defaultInstance.parse("/api/v1/conversations/{id}/stream");
    private static final PathPattern CONVERSATION_EVENTS =
            PathPatternParser.defaultInstance.parse("/api/v1/conversations/{id}/events");

    public static String conversationWebSocket(PathContainer path) {
        var match = CONVERSATION_WS.matchAndExtract(path);
        return match == null ? null : match.getUriVariables().get("id");
    }

    private static final PathPattern WEBSOCKET = PathPatternParser.defaultInstance.parse("/ws");
    private static final PathPattern V1_EVENTS =
            PathPatternParser.defaultInstance.parse("/api/v1/tasks/{id}/events");
    private static final PathPattern V2_EVENTS =
            PathPatternParser.defaultInstance.parse("/api/v2/tasks/{id}/events");
    private static final PathPattern V3_EVENTS =
            PathPatternParser.defaultInstance.parse("/api/v3/tasks/{id}/events");
    private static final PathPattern[] TASK_WEBSOCKETS = {
        PathPatternParser.defaultInstance.parse("/api/v1/tasks/{id}/events/ws"),
        PathPatternParser.defaultInstance.parse("/api/v2/tasks/{id}/events/ws"),
        PathPatternParser.defaultInstance.parse("/api/v3/tasks/{id}/events/ws")
    };

    private static final PathPattern ACCOUNT_CHANNEL_EVENTS =
            PathPatternParser.defaultInstance.parse(
                    "/api/account/conversations/{id}/channels/{channel}/devices/{device}/events");

    private StreamRoutes() {}

    public record TaskWebSocket(int protocol, String taskId) {}

    public static TaskWebSocket taskWebSocket(PathContainer path) {
        for (int i = 0; i < TASK_WEBSOCKETS.length; i++) {
            var match = TASK_WEBSOCKETS[i].matchAndExtract(path);
            if (match != null) return new TaskWebSocket(i + 1, match.getUriVariables().get("id"));
        }
        return null;
    }

    public static boolean websocket(PathContainer path) {
        return WEBSOCKET.matches(path)
                || taskWebSocket(path) != null
                || CONVERSATION_WS.matches(path);
    }

    public static boolean taskEvents(PathContainer path) {
        return ACCOUNT_CHANNEL_EVENTS.matches(path)
                || CONVERSATION_EVENTS.matches(path)
                || V1_EVENTS.matches(path)
                || V2_EVENTS.matches(path)
                || V3_EVENTS.matches(path);
    }

    public static boolean taskEvents(String rawRequestUri) {
        // fullPath() is already decoded by Reactor Netty. Parse the raw URI once,
        // preserving encoded separators and delimiters within each segment.
        return taskEvents(
                RequestPath.parse(URI.create(rawRequestUri), null).pathWithinApplication());
    }
}
