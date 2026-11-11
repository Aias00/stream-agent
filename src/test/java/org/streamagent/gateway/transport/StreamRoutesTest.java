package org.streamagent.gateway.transport;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.RequestPath;

class StreamRoutesTest {
    @Test
    void matchesDecodedSegmentsWithoutDecodingSeparatorsTwice() {
        for (var path :
                new String[] {
                    "/api/v1/tasks/id/events",
                    "/api;v=x/v2/tasks/id/events;v=1",
                    "/%61pi/v1/tasks/id/%65vents",
                    "/api/v1/tasks/a%2Fb/events",
                    "/api/v3/tasks/id/events"
                }) {
            assertTrue(StreamRoutes.taskEvents(path + "?after=1"), path);
            assertTrue(
                    StreamRoutes.taskEvents(RequestPath.parse(path, null).pathWithinApplication()),
                    path);
        }
        for (var path :
                new String[] {
                    "/api/v4/tasks/id/events",
                    "/api/v1/tasks/id/events/extra",
                    "/api/v1/tasks/id/%2565vents",
                    "/api/v1/tasks/id/events%3Bv=1",
                    "/api%2Fv1/tasks/id/events"
                }) assertFalse(StreamRoutes.taskEvents(path), path);
        for (var path : new String[] {"/ws", "/ws;v=1", "/w%73"})
            assertTrue(StreamRoutes.websocket(RequestPath.parse(path, null)), path);
        for (var path : new String[] {"/ws/other", "/ws%3Bv=1", "/w%2573"})
            assertFalse(StreamRoutes.websocket(RequestPath.parse(path, null)), path);
    }

    @Test
    void taskWebSocketsUseTheSameDecodedRouteForAdmissionAndNetworkGuards() {
        for (int version = 1; version <= 3; version++)
            for (var path :
                    new String[] {
                        "/api/v" + version + "/tasks/id/events/ws",
                        "/%61pi/v" + version + "/tasks/a%2Fb/%65vents/w%73;v=1"
                    }) {
                var parsed = RequestPath.parse(path, null);
                var route = StreamRoutes.taskWebSocket(parsed);
                assertNotNull(route, path);
                assertEquals(version, route.protocol());
                assertTrue(StreamRoutes.websocket(parsed));
                assertEquals(path.contains("a%2Fb") ? "a/b" : "id", route.taskId());
                assertFalse(StreamRoutes.taskEvents(parsed));
            }
        for (var path :
                new String[] {
                    "/api/v4/tasks/id/events/ws",
                    "/api/v1/tasks/id/events/ws/extra",
                    "/api%2Fv1/tasks/id/events/ws",
                    "/api/v1/tasks/id/events/w%2573",
                    "/api/v1/tasks/id/events/ws%3Bv=1"
                }) {
            assertNull(StreamRoutes.taskWebSocket(RequestPath.parse(path, null)), path);
            assertFalse(StreamRoutes.websocket(RequestPath.parse(path, null)), path);
        }
    }
}
