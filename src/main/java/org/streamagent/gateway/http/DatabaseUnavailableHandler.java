package org.streamagent.gateway.http;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.core.annotation.Order;
import org.springframework.http.*;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.server.*;

import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;

/** Also handles connection acquisition failures raised by authentication WebFilters. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@Order(-2)
public class DatabaseUnavailableHandler implements WebExceptionHandler {
    private static final byte[] BODY =
            "{\"error\":\"database_unavailable\"}".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BUSY_BODY =
            "{\"error\":\"database_busy\"}".getBytes(StandardCharsets.UTF_8);
    private final Counter unavailable;

    public DatabaseUnavailableHandler(MeterRegistry meters) {
        unavailable =
                Counter.builder("agent.database.unavailable.responses")
                        .description(
                                "HTTP responses rejected because a database connection could not be"
                                        + " acquired")
                        .register(meters);
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable failure) {
        if (!(failure instanceof CannotGetJdbcConnectionException
                        || failure instanceof CannotCreateTransactionException
                        || failure instanceof DatabaseTasks.Rejected)
                || exchange.getResponse().isCommitted()) return Mono.error(failure);
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, "1");
        boolean busy = failure instanceof DatabaseTasks.Rejected;
        if (!busy) unavailable.increment();
        return response.writeWith(
                Mono.just(response.bufferFactory().wrap(busy ? BUSY_BODY : BODY)));
    }
}
