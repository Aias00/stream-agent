package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Scoped, bounded, self-reported timings; no content, task mutations or identity metric labels. */
public final class ClientObservations {
    public static final long RETENTION = 7L * 86400000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FIELDS =
            Set.of(
                    "observation_id",
                    "basis",
                    "mode",
                    "source",
                    "outcome",
                    "first_content_ms",
                    "terminal_received_ms",
                    "business_commit_ms",
                    "elapsed_ms");

    private ClientObservations() {}

    public static Map<String, Object> record(
            JdbcTemplate db, MeterRegistry meters, String task, byte[] bytes) {
        if (bytes.length > 4096) throw bad();
        final JsonNode data;
        try {
            var text =
                    java.nio.charset.StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                            .decode(java.nio.ByteBuffer.wrap(bytes))
                            .toString();
            data =
                    org.streamagent.infrastructure.validation.BoundedJsonSchema.parseObject(
                            text, 4096);
        } catch (Exception bad) {
            throw bad();
        }
        var names = new HashSet<String>();
        data.fieldNames().forEachRemaining(names::add);
        if (!names.equals(FIELDS)) throw bad();
        String id = text(data, "observation_id"),
                basis = text(data, "basis"),
                mode = text(data, "mode"),
                source = text(data, "source"),
                outcome = text(data, "outcome");
        if (!id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                || !Set.of("request", "observation").contains(basis)
                || !Set.of("initial", "resumed", "replay").contains(mode)
                || !Set.of("typescript-sdk", "java-sdk", "browser", "backend").contains(source)
                || !Set.of(
                                "completed",
                                "task_failed",
                                "task_cancelled",
                                "observation_cancelled",
                                "interrupted")
                        .contains(outcome)) throw bad();
        long elapsed = value(data, "elapsed_ms");
        Long first = optional(data, "first_content_ms"),
                terminal = optional(data, "terminal_received_ms"),
                commit = optional(data, "business_commit_ms");
        if (first != null && first > elapsed
                || terminal != null && (terminal > elapsed || first != null && terminal < first)
                || commit != null && (commit > elapsed || terminal == null || commit < terminal))
            throw bad();
        var canonical = new TreeMap<String, Object>();
        for (String field : FIELDS)
            canonical.put(
                    field,
                    data.get(field).isNull()
                            ? null
                            : data.get(field).isNumber()
                                    ? data.get(field).longValue()
                                    : data.get(field).textValue());
        String body;
        try {
            body = JSON.writeValueAsString(canonical);
        } catch (Exception failure) {
            throw bad();
        }
        String hash = org.streamagent.domain.context.TextTerms.hash(body);
        boolean saved =
                Boolean.TRUE.equals(
                        new TransactionTemplate(
                                        new DataSourceTransactionManager(
                                                Objects.requireNonNull(db.getDataSource())))
                                .execute(
                                        tx -> {
                                            long
                                                    created =
                                                            db.queryForObject(
                                                                    "SELECT created_at FROM"
                                                                        + " agent_api_task WHERE"
                                                                        + " task_id=? FOR UPDATE",
                                                                    Long.class,
                                                                    task),
                                                    now =
                                                            org.streamagent.infrastructure
                                                                    .persistence.DatabaseClock.now(
                                                                    db);
                                            var existing =
                                                    db.queryForList(
                                                            "SELECT fingerprint FROM"
                                                                + " agent_client_observation WHERE"
                                                                + " task_id=? AND observation_id=?",
                                                            String.class,
                                                            task,
                                                            id);
                                            if (!existing.isEmpty()) {
                                                if (!hash.equals(existing.getFirst()))
                                                    throw new ApiProblem(
                                                            409, "CLIENT_OBSERVATION_CONFLICT");
                                                return false;
                                            }
                                            if (created + RETENTION < now)
                                                throw new ApiProblem(
                                                        410, "CLIENT_OBSERVATION_WINDOW_EXPIRED");
                                            if (db.queryForObject(
                                                            "SELECT COUNT(*) FROM"
                                                                + " agent_client_observation WHERE"
                                                                + " task_id=?",
                                                            Integer.class,
                                                            task)
                                                    >= 16)
                                                throw new ApiProblem(
                                                        429, "CLIENT_OBSERVATION_LIMITED");
                                            db.update(
                                                    "INSERT INTO agent_client_observation"
                                                            + " VALUES(?,?,?,?,?)",
                                                    task,
                                                    id,
                                                    hash,
                                                    body,
                                                    now);
                                            return true;
                                        }));
        if (saved && meters != null)
            try {
                meters.counter(
                                "agent.client.observations",
                                "basis",
                                basis,
                                "mode",
                                mode,
                                "source",
                                source,
                                "outcome",
                                outcome,
                                "content",
                                first == null ? "absent" : "received")
                        .increment();
                for (String boundary :
                        List.of("first_content_ms", "terminal_received_ms", "business_commit_ms"))
                    if (!data.path(boundary).isNull())
                        Timer.builder("agent.client.latency")
                                .tags(
                                        "basis",
                                        basis,
                                        "mode",
                                        mode,
                                        "source",
                                        source,
                                        "outcome",
                                        outcome,
                                        "boundary",
                                        boundary)
                                .description(
                                        "Self-reported monotonic client intervals, not server or"
                                                + " model latency")
                                .minimumExpectedValue(Duration.ofMillis(1))
                                .maximumExpectedValue(Duration.ofDays(1))
                                .publishPercentileHistogram()
                                .register(meters)
                                .record(data.path(boundary).longValue(), TimeUnit.MILLISECONDS);
            } catch (RuntimeException ignored) {
            }
        return Map.of("observation_id", id, "accepted", true);
    }

    private static ApiProblem bad() {
        return new ApiProblem(400, "INVALID_CLIENT_OBSERVATION");
    }

    private static String text(JsonNode n, String k) {
        if (!n.path(k).isTextual()) throw bad();
        return n.path(k).textValue();
    }

    private static long value(JsonNode n, String k) {
        if (!n.path(k).isIntegralNumber()
                || !n.path(k).canConvertToLong()
                || n.path(k).longValue() < 0
                || n.path(k).longValue() > 86400000) throw bad();
        return n.path(k).longValue();
    }

    private static Long optional(JsonNode n, String k) {
        return n.path(k).isNull() ? null : value(n, k);
    }
}
