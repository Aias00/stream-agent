package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/** Evidence delivery coverage, not a claim that the model understood every line. */
public final class ResourceDiffCoverage {
    private ResourceDiffCoverage() {}

    public static List<Map<String, Object>> read(JdbcTemplate db, String run) {
        var json = new ObjectMapper();
        var groups = new LinkedHashMap<String, List<JsonNode>>();
        for (String value :
                db.queryForList(
                        "SELECT result_json FROM agent_tool_call WHERE run_id=? AND"
                            + " tool_name='resource_diff' AND status='COMPLETED' ORDER BY ordinal"
                            + " LIMIT 256",
                        String.class,
                        run))
            try {
                var envelope = json.readTree(value);
                if (!envelope.path("ok").asBoolean(false) || !envelope.path("value").isObject())
                    continue;
                var n = envelope.path("value");
                if (!Set.of("", "review-discussion").contains(n.path("path").asText("missing"))
                        || !n.path("sha256").asText().matches("[a-f0-9]{64}")
                        || !n.path("total_characters").canConvertToInt()) continue;
                String key =
                        n.path("base_resource_id").asText()
                                + ":"
                                + n.path("resource_id").asText()
                                + ":"
                                + n.path("sha256").asText()
                                + ":"
                                + n.path("path").asText();
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(n);
            } catch (Exception ignored) {
            }
        var result = new ArrayList<Map<String, Object>>();
        for (var pages : groups.values()) {
            pages.sort(Comparator.comparingInt(n -> n.path("offset").asInt()));
            var first = pages.getFirst();
            int total = first.path("total_characters").asInt(), end = 0;
            if (total < 0 || total > 64 * 1024 * 1024) continue;
            for (var page : pages) {
                int start = page.path("offset").asInt(-1),
                        next = page.path("next_offset").asInt(-1);
                if (page.path("total_characters").asInt(-1) != total
                        || start < 0
                        || next < start
                        || next > total
                        || page.path("text").asText().length() != next - start) continue;
                if (start <= end) end = Math.max(end, next);
            }
            result.add(
                    Map.of(
                            "path",
                            first.path("path").asText(),
                            "base_resource_id",
                            first.path("base_resource_id").asText(),
                            "resource_id",
                            first.path("resource_id").asText(),
                            "sha256",
                            first.path("sha256").asText(),
                            "total_characters",
                            total,
                            "covered_prefix_characters",
                            end,
                            "complete",
                            end == total));
        }
        return List.copyOf(result);
    }
}
