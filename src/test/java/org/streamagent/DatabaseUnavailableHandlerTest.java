package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.streamagent.gateway.http.DatabaseUnavailableHandler;

import java.sql.SQLException;

class DatabaseUnavailableHandlerTest {
    static final class ClosingMeters extends SimpleMeterRegistry implements AutoCloseable {}

    @Test
    void countsConnectionFailuresWithoutRecordingCredentialsOrRequestIdentifiers() {
        try (var meters = new ClosingMeters()) {
            var handler = new DatabaseUnavailableHandler(meters);
            var exchange =
                    MockServerWebExchange.from(
                            MockServerHttpRequest.get("/api/sessions/private-id"));
            handler.handle(
                            exchange,
                            new CannotGetJdbcConnectionException(
                                    "private driver detail", new SQLException("private URL")))
                    .block();
            assertEquals(503, exchange.getResponse().getStatusCode().value());
            assertEquals(
                    "{\"error\":\"database_unavailable\"}",
                    exchange.getResponse().getBodyAsString().block());
            var counter = meters.get("agent.database.unavailable.responses").counter();
            assertEquals(1, counter.count());
            assertTrue(counter.getId().getTags().isEmpty());
        }
    }

    @Test
    void integrityErrorsRetainTheirOriginalExceptionAndAreNotCountedAsUnavailable() {
        try (var meters = new ClosingMeters()) {
            var handler = new DatabaseUnavailableHandler(meters);
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/sessions"));
            var original = new DuplicateKeyException("duplicate command");
            assertSame(
                    original,
                    assertThrows(
                            DuplicateKeyException.class,
                            () -> handler.handle(exchange, original).block()));
            assertEquals(0, meters.get("agent.database.unavailable.responses").counter().count());
        }
    }

    @Test
    void committedResponsesAreNeverRewrittenOrCountedAsNew503Responses() {
        try (var meters = new ClosingMeters()) {
            var handler = new DatabaseUnavailableHandler(meters);
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/sessions"));
            exchange.getResponse().setComplete().block();
            var original = new CannotGetJdbcConnectionException("connection unavailable");
            assertSame(
                    original,
                    assertThrows(
                            CannotGetJdbcConnectionException.class,
                            () -> handler.handle(exchange, original).block()));
            assertEquals(0, meters.get("agent.database.unavailable.responses").counter().count());
            assertTrue(exchange.getResponse().getHeaders().getOrEmpty("Retry-After").isEmpty());
        }
    }
}
