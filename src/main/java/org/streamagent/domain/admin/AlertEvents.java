package org.streamagent.domain.admin;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

/** One durable row per fingerprint/start, monotonically transitioning from firing to resolved. */
@Component
public final class AlertEvents {
    private static final Set<String> LABELS =
            Set.of(
                    "alertname",
                    "severity",
                    "notify",
                    "client_id",
                    "job",
                    "instance",
                    "job_key",
                    "state");
    private static final ObjectMapper JSON =
            new ObjectMapper()
                    .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AlertSettings settings;

    public AlertEvents(JdbcTemplate db, TransactionTemplate tx, AlertSettings settings) {
        this.db = db;
        this.tx = tx;
        this.settings = settings;
    }

    public record Event(
            String id,
            String fingerprint,
            String alertname,
            String status,
            String severity,
            @com.fasterxml.jackson.annotation.JsonProperty("notify") String notification,
            String summary,
            String summaryZh,
            String description,
            Map<String, String> labels,
            long startsAt,
            Long endsAt,
            long receivedAt,
            String groupKey) {}

    public record Page(List<Event> items, String nextCursor) {}

    public record Count(String alertname, long last24h, long last7d, long currentlyFiring) {}

    public record Summary(List<Count> items) {}

    public int ingest(byte[] raw) {
        if (raw.length > settings.maxBodyBytes())
            throw new IllegalArgumentException("alert body too large");
        final JsonNode root;
        try {
            root = JSON.readTree(raw);
        } catch (java.io.IOException ex) {
            throw new IllegalArgumentException("invalid alert JSON");
        }
        object(root);
        if (!text(root, "version", 8, true).equals("4"))
            throw new IllegalArgumentException("unsupported webhook version");
        status(text(root, "status", 16, true));
        String group = text(root, "groupKey", 1024, true);
        text(root, "receiver", 256, true);
        for (String field : List.of("groupLabels", "commonLabels", "commonAnnotations"))
            stringMap(root.get(field));
        text(root, "externalURL", 4096, false);
        if (root.has("truncatedAlerts")
                && (!root.get("truncatedAlerts").canConvertToLong()
                        || !root.get("truncatedAlerts").isIntegralNumber()
                        || root.get("truncatedAlerts").asLong() < 0))
            throw new IllegalArgumentException("invalid truncatedAlerts");
        var alerts = root.get("alerts");
        if (alerts == null || !alerts.isArray() || alerts.size() > settings.maxAlerts())
            throw new IllegalArgumentException("invalid alert count");
        long now = DatabaseClock.now(db);
        List<Event> events = new ArrayList<>();
        for (var alert : alerts) {
            object(alert);
            String state = status(text(alert, "status", 16, true));
            String fingerprint = text(alert, "fingerprint", 16, true).toLowerCase(Locale.ROOT);
            if (!fingerprint.matches("[a-f0-9]{16}"))
                throw new IllegalArgumentException("invalid fingerprint");
            var labels = stringMap(alert.get("labels"));
            var annotations = stringMap(alert.get("annotations"));
            Map<String, String> safe = new TreeMap<>();
            for (String key : LABELS)
                if (labels.has(key))
                    safe.put(
                            key,
                            text(
                                    labels,
                                    key,
                                    key.equals("alertname") ? 256 : 512,
                                    key.equals("alertname")));
            if (encode(safe).length() > 8192)
                throw new IllegalArgumentException("alert labels too large");
            String name = text(labels, "alertname", 256, true);
            String severity = text(labels, "severity", 32, false);
            String notify = labels.has("notify") ? text(labels, "notify", 16, true) : "none";
            if (!Set.of("human", "record", "none").contains(notify))
                throw new IllegalArgumentException("invalid notify");
            long start = timestamp(text(alert, "startsAt", 64, true));
            long end = timestamp(text(alert, "endsAt", 64, true));
            if (start < 0 || (state.equals("resolved") && end < start))
                throw new IllegalArgumentException("invalid episode times");
            text(alert, "generatorURL", 4096, false);
            events.add(
                    new Event(
                            UUID.randomUUID().toString(),
                            fingerprint,
                            name,
                            state,
                            severity,
                            notify,
                            annotation(annotations, "summary", 1024),
                            annotation(annotations, "summary_zh", 1024),
                            annotation(annotations, "description", 4096),
                            safe,
                            start,
                            state.equals("resolved") ? end : null,
                            now,
                            group));
        }
        // Validate the entire delivery before writing. Retries and out-of-order delivery are safe.
        // Consistent lock order also covers overlapping multi-alert deliveries.
        events.sort(Comparator.comparing(Event::fingerprint).thenComparingLong(Event::startsAt));
        tx.executeWithoutResult(
                ignored -> {
                    for (var e : events) {
                        // Operator archives only this fingerprint/start episode, never future alerts.
                        if (!db.queryForList("SELECT id FROM agent_alert_archive WHERE fingerprint=? AND starts_at=? FOR UPDATE",e.fingerprint(),e.startsAt()).isEmpty()) continue;
                        db.update(
                                "INSERT INTO"
                                    + " agent_alert_event(id,fingerprint,alertname,status,severity,notify,summary,summary_zh,description,labels_json,starts_at,ends_at,received_at,group_key)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                                    + " ends_at=CASE WHEN status='firing' AND ?='resolved' THEN ?"
                                    + " ELSE ends_at END,status=CASE WHEN ?='resolved' THEN"
                                    + " 'resolved' ELSE status END",
                                e.id(),
                                e.fingerprint(),
                                e.alertname(),
                                e.status(),
                                e.severity(),
                                e.notification(),
                                e.summary(),
                                e.summaryZh(),
                                e.description(),
                                encode(e.labels()),
                                e.startsAt(),
                                e.endsAt(),
                                e.receivedAt(),
                                e.groupKey(),
                                e.status(),
                                e.endsAt(),
                                e.status());
                    }
                });
        return events.size();
    }

    public Page list(
            String notify,
            String status,
            String alertname,
            String since,
            String cursor,
            int limit) {
        if (!Set.of("human", "record", "all").contains(notify)
                || !Set.of("firing", "resolved", "all").contains(status)
                || limit < 1
                || limit > 100
                || alertname.length() > 256
                || cursor.length() > 128)
            throw new IllegalArgumentException("invalid alert filter");
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (!notify.equals("all")) {
            where.append(" AND notify=?");
            args.add(notify);
        }
        if (!status.equals("all")) {
            where.append(" AND status=?");
            args.add(status);
        }
        if (!alertname.isEmpty()) {
            where.append(" AND alertname=?");
            args.add(alertname);
        }
        if (!since.isEmpty()) {
            where.append(" AND starts_at>=?");
            args.add(timestamp(since));
        }
        if (!cursor.isEmpty()) {
            try {
                String[] parts =
                        new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
                                .split(":", -1);
                if (parts.length != 2 || !UUID.fromString(parts[1]).toString().equals(parts[1]))
                    throw new IllegalArgumentException();
                long received = Long.parseLong(parts[0]);
                if (received < 0) throw new IllegalArgumentException();
                where.append(" AND (received_at<? OR (received_at=? AND id<?))");
                args.add(received);
                args.add(received);
                args.add(parts[1]);
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException("invalid alert cursor");
            }
        }
        args.add(limit + 1);
        var rows =
                db.query(
                        "SELECT * FROM agent_alert_event"
                                + where
                                + " ORDER BY received_at DESC,id DESC LIMIT ?",
                        (r, n) -> event(r),
                        args.toArray());
        boolean more = rows.size() > limit;
        var items = List.copyOf(rows.subList(0, Math.min(limit, rows.size())));
        String next = null;
        if (more) {
            var last = items.getLast();
            next =
                    Base64.getUrlEncoder()
                            .withoutPadding()
                            .encodeToString(
                                    (last.receivedAt() + ":" + last.id())
                                            .getBytes(StandardCharsets.UTF_8));
        }
        return new Page(items, next);
    }

    public Summary summary() {
        long now = DatabaseClock.now(db);
        return new Summary(
                db.query(
                        "SELECT alertname,SUM(CASE WHEN starts_at>=? THEN 1 ELSE 0 END) AS"
                                + " day_count,SUM(CASE WHEN starts_at>=? THEN 1 ELSE 0 END) AS"
                                + " week_count,SUM(CASE WHEN status='firing' THEN 1 ELSE 0 END) AS"
                                + " firing_count FROM agent_alert_event WHERE starts_at>=? OR"
                                + " status='firing' GROUP BY alertname ORDER BY alertname",
                        (r, n) ->
                                new Count(
                                        r.getString("alertname"),
                                        r.getLong("day_count"),
                                        r.getLong("week_count"),
                                        r.getLong("firing_count")),
                        now - 86400000L,
                        now - 7 * 86400000L,
                        now - 7 * 86400000L));
    }

    public int cleanup() {
        long cutoff = DatabaseClock.now(db) - settings.retentionDays() * 86400000L;
        var ids =
                db.queryForList(
                        "SELECT id FROM agent_alert_event WHERE received_at<? ORDER BY"
                                + " received_at,id LIMIT ?",
                        String.class,
                        cutoff,
                        settings.cleanupBatchSize());
        int count = 0;
        for (String id : ids)
            count +=
                    db.update(
                            "DELETE FROM agent_alert_event WHERE id=? AND received_at<?",
                            id,
                            cutoff);
        return count;
    }

    private static Event event(ResultSet r) throws SQLException {
        Map<String, String> labels = new TreeMap<>();
        try {
            JSON.readTree(r.getString("labels_json"))
                    .fields()
                    .forEachRemaining(e -> labels.put(e.getKey(), e.getValue().textValue()));
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
        return new Event(
                r.getString("id"),
                r.getString("fingerprint"),
                r.getString("alertname"),
                r.getString("status"),
                r.getString("severity"),
                r.getString("notify"),
                r.getString("summary"),
                r.getString("summary_zh"),
                r.getString("description"),
                labels,
                r.getLong("starts_at"),
                (Long) r.getObject("ends_at"),
                r.getLong("received_at"),
                r.getString("group_key"));
    }

    private static String encode(Map<String, String> labels) {
        try {
            return JSON.writeValueAsString(labels);
        } catch (java.io.IOException ex) {
            throw new IllegalArgumentException(ex);
        }
    }

    private static void object(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("expected object");
    }

    private static JsonNode stringMap(JsonNode node) {
        object(node);
        node.elements()
                .forEachRemaining(
                        value -> {
                            if (!value.isTextual())
                                throw new IllegalArgumentException("expected string map");
                        });
        return node;
    }

    private static String text(JsonNode node, String key, int max, boolean required) {
        var value = node.get(key);
        if (value == null && !required) return "";
        if (value == null
                || !value.isTextual()
                || value.textValue().length() > max
                || (required && value.textValue().isBlank()))
            throw new IllegalArgumentException("invalid " + key);
        return value.textValue();
    }

    private static String annotation(JsonNode node, String key, int max) {
        String value = node.has(key) ? node.get(key).textValue() : "";
        return value.substring(0, Math.min(max, value.length()));
    }

    private static String status(String value) {
        if (!Set.of("firing", "resolved").contains(value))
            throw new IllegalArgumentException("invalid alert status");
        return value;
    }

    private static long timestamp(String value) {
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("invalid alert timestamp");
        }
    }
}
