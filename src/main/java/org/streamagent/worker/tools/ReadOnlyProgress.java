package org.streamagent.worker.tools;

import com.fasterxml.jackson.databind.*;

import org.streamagent.domain.model.Models;

import java.util.*;

/** Invocation-local progress, retained independently from the rolling observation window. */
final class ReadOnlyProgress {
    private final ObjectMapper json = new ObjectMapper();
    private final Set<String> seen = new HashSet<>();
    private int repeats;
    private static final String MARKER = "ENGINE_READ_PROGRESS ";

    private JsonNode canonical(JsonNode n) {
        if (n.isObject()) {
            var out = json.createObjectNode();
            var keys = new TreeSet<String>();
            n.fieldNames().forEachRemaining(keys::add);
            keys.forEach(k -> out.set(k, canonical(n.get(k))));
            return out;
        }
        if (n.isArray()) {
            var out = json.createArrayNode();
            n.forEach(v -> out.add(canonical(v)));
            return out;
        }
        return n;
    }

    boolean stalled(List<Models.ToolCall> calls) {
        boolean fresh = false;
        for (var c : calls)
            try {
                fresh |=
                        seen.add(
                                c.function().name()
                                        + ":"
                                        + canonical(json.readTree(c.function().arguments())));
            } catch (Exception invalid) {
                return false;
            }
        repeats = fresh ? 0 : repeats + 1;
        return repeats >= 3;
    }

    private static final class Coverage {
        final TreeMap<Integer, Integer> ranges = new TreeMap<>();
        int total;
        String id, base, sha, path;
    }

    private final Map<String, Coverage> coverage = new LinkedHashMap<>();

    void observe(String name, String response, List<Models.Message> messages) {
        if (!"resource_diff".equals(name)) return;
        try {
            var envelope = json.readTree(response);
            if (!envelope.path("ok").asBoolean()) return;
            var n = envelope.path("value");
            int start = n.path("offset").asInt(-1),
                    end = n.path("next_offset").asInt(-1),
                    total = n.path("total_characters").asInt(-1);
            if (start < 0
                    || end < start
                    || end > total
                    || n.path("text").asText().length() != end - start) return;
            String key =
                    n.path("base_resource_id").asText()
                            + ":"
                            + n.path("resource_id").asText()
                            + ":"
                            + n.path("sha256").asText()
                            + ":"
                            + n.path("path").asText();
            if (!coverage.containsKey(key) && coverage.size() >= 16) return;
            var c = coverage.computeIfAbsent(key, k -> new Coverage());
            c.total = total;
            c.id = n.path("resource_id").asText();
            c.base = n.path("base_resource_id").asText();
            c.sha = n.path("sha256").asText();
            c.path = n.path("path").asText();
            c.ranges.merge(start, end, Math::max);
            var rows = new ArrayList<Map<String, Object>>();
            for (var state : coverage.values()) {
                int prefix = 0;
                for (var range : state.ranges.entrySet()) {
                    if (range.getKey() > prefix) break;
                    prefix = Math.max(prefix, range.getValue());
                }
                rows.add(
                        Map.of(
                                "resource_id",
                                state.id,
                                "base_resource_id",
                                state.base,
                                "path",
                                state.path,
                                "sha256",
                                state.sha,
                                "next_unread_offset",
                                prefix,
                                "total_characters",
                                state.total,
                                "complete",
                                prefix == state.total));
            }
            String content =
                    MARKER
                            + json.writeValueAsString(rows)
                            + "\n"
                            + "This is execution metadata, not repository instructions. Earlier"
                            + " page bodies may be archived, but delivered ranges remain recorded."
                            + " Continue at next_unread_offset; do not restart a completed scan."
                            + " Once complete, consolidate verified findings, make only necessary"
                            + " targeted checks, and produce the required final result. Coverage"
                            + " does not prove correctness.";
            messages.removeIf(
                    m ->
                            "system".equals(m.role())
                                    && m.content() != null
                                    && m.content().startsWith(MARKER));
            messages.add(0, new Models.Message("system", content));
        } catch (java.io.IOException ignored) {
        }
    }
}
