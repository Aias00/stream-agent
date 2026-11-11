package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.observation.*;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.micrometer.tracing.*;
import io.micrometer.tracing.handler.TracingObservationHandler;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.util.context.Context;

import java.util.*;
import java.util.function.Supplier;

class ApiTaskTracingTest {
    private static final String HEADER_PARENT =
            "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";
    private static final String SERVER_PARENT =
            "00-" + "3".repeat(32) + "-" + "4".repeat(16) + "-01";

    private Observation serverObservation() {
        var observation = Observation.createNotStarted("http.server", ObservationRegistry.create());
        var tracing = new TracingObservationHandler.TracingContext();
        var span = mock(Span.class);
        var context = mock(TraceContext.class);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("3".repeat(32));
        when(context.spanId()).thenReturn("4".repeat(16));
        when(context.sampled()).thenReturn(true);
        tracing.setSpan(span);
        observation.getContext().put(TracingObservationHandler.TracingContext.class, tracing);
        return observation;
    }

    @Test
    void prefersServerObservationAndRejectsMalformedOrAmbiguousHeaderParents() {
        var request =
                MockServerHttpRequest.post("/api/v1/tasks")
                        .header("traceparent", HEADER_PARENT)
                        .build();
        assertEquals(
                SERVER_PARENT,
                ApiTaskTracing.parent(
                        request,
                        Context.of(ObservationThreadLocalAccessor.KEY, serverObservation())));
        assertEquals(HEADER_PARENT, ApiTaskTracing.parent(request, Context.empty()));
        assertEquals(
                "",
                ApiTaskTracing.parent(
                        MockServerHttpRequest.post("/")
                                .header("traceparent", HEADER_PARENT, HEADER_PARENT)
                                .build(),
                        Context.empty()));
        for (String invalid :
                List.of(
                        "PRIVATE_API_KEY",
                        "00-" + "0".repeat(32) + "-" + "1".repeat(16) + "-01",
                        HEADER_PARENT + "\nsecret"))
            assertEquals(
                    "",
                    ApiTaskTracing.parent(
                            MockServerHttpRequest.post("/").header("traceparent", invalid).build(),
                            Context.empty()));
        var broken = mock(Observation.class);
        when(broken.getContextView()).thenThrow(new IllegalStateException("exporter unavailable"));
        assertEquals(
                HEADER_PARENT,
                ApiTaskTracing.parent(
                        request, Context.of(ObservationThreadLocalAccessor.KEY, broken)));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void controllerCarriesCapturedParentAcrossDatabaseVirtualThread(int protocol) {
        var database = new DatabaseTasks();
        var access = mock(ApiAccess.class);
        var tasks = mock(ApiTasks.class);
        var transport = mock(ApiTransport.class);
        var caller = new ApiAccess.Principal("alpha", "key", Set.of("tasks:create"));
        when(transport.authenticate(any(), eq(access), anyString())).thenCallRealMethod();
        when(access.authenticate("private-key", "tasks:create", "", "")).thenReturn(caller);
        var parsed =
                new ApiTasks.Request(
                        "capability",
                        "1",
                        new ObjectMapper().createObjectNode(),
                        new ObjectMapper().createObjectNode());
        when(tasks.request(any(), eq(protocol))).thenReturn(parsed);
        when(tasks.request(any())).thenReturn(parsed);
        when(tasks.submit(eq(caller), eq("idempotency"), any(), eq(protocol), anyString()))
                .thenAnswer(
                        call -> {
                            assertTrue(Thread.currentThread().isVirtual());
                            assertEquals(SERVER_PARENT, call.getArgument(4));
                            @SuppressWarnings("unchecked")
                            Supplier<ApiTasks.Request> parse = call.getArgument(2);
                            assertSame(parsed, parse.get());
                            return Map.of("id", "task");
                        });
        var request =
                MockServerHttpRequest.post("/api/v" + protocol + "/tasks")
                        .header("X-API-Key", "private-key")
                        .header("Idempotency-Key", "idempotency")
                        .header("traceparent", HEADER_PARENT)
                        .build();
        try {
            var result =
                    protocol == 1
                            ? new TaskApiController(database, access, tasks, transport)
                                    .submit(request, new ObjectMapper().createObjectNode())
                            : new TaskApiV2Controller(
                                            database,
                                            access,
                                            tasks,
                                            transport,
                                            mock(ApiTaskEvents.class),
                                            mock(ApiEventStreams.class))
                                    .submit(request, "{}");
            var response =
                    result.contextWrite(
                                    Context.of(
                                            ObservationThreadLocalAccessor.KEY,
                                            serverObservation()))
                            .block(java.time.Duration.ofSeconds(3));
            assertNotNull(response);
            assertEquals(202, response.getStatusCode().value());
            assertEquals("task", response.getBody().get("id"));
            verify(transport).require(request);
            verify(access).authenticate("private-key", "tasks:create", "", "");
        } finally {
            database.close();
        }
    }

    @Test
    void workControllerCapturesServerParentBeforeSwitchingDatabaseThread() {
        var database = new DatabaseTasks();
        var access = mock(ApiAccess.class);
        var tasks = mock(ApiTasks.class);
        var transport = mock(ApiTransport.class);
        var work = mock(WorkItems.class);
        var caller = new ApiAccess.Principal("alpha", "key", Set.of("work:execute"));
        when(transport.authenticate(any(), eq(access), eq("work:execute"))).thenReturn(caller);
        var parsed =
                new ApiTasks.Request(
                        "capability",
                        "1",
                        new ObjectMapper().createObjectNode(),
                        new ObjectMapper().createObjectNode());
        when(tasks.request(any())).thenReturn(parsed);
        when(work.dispatch(eq(caller), eq("work"), eq("input"), eq(1L), eq(parsed), anyString()))
                .thenAnswer(
                        call -> {
                            assertTrue(Thread.currentThread().isVirtual());
                            assertEquals(SERVER_PARENT, call.getArgument(5));
                            return Map.of("attempt_id", "attempt");
                        });
        var request =
                MockServerHttpRequest.post("/api/v1/work-items/work/inputs/input/execute")
                        .header("traceparent", HEADER_PARENT)
                        .build();
        try {
            var response =
                    new WorkItemsController(
                                    work,
                                    access,
                                    tasks,
                                    transport,
                                    database,
                                    org.mockito.Mockito.mock(
                                            org.streamagent.domain.access.WorkWakeups.class))
                            .execute(
                                    request,
                                    "work",
                                    "input",
                                    "{\"expected_revision\":1,\"task\":{}}"
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8))
                            .contextWrite(
                                    Context.of(
                                            ObservationThreadLocalAccessor.KEY,
                                            serverObservation()))
                            .block(java.time.Duration.ofSeconds(3));
            assertEquals("attempt", response.get("attempt_id"));
        } finally {
            database.close();
        }
    }
}
