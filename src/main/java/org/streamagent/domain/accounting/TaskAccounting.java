package org.streamagent.domain.accounting;

import com.fasterxml.jackson.databind.*;

import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.util.*;

/**
 * Read-only accounting of every recorded attempt, including failed epochs. Unknown is never zero.
 */
public final class TaskAccounting {
    private static final ObjectMapper JSON = new ObjectMapper();

    private TaskAccounting() {}

    public static Map<String, Object> summary(JdbcTemplate db, String run, boolean terminal) {
        var totals = new TreeMap<String, BigDecimal>();
        var versions = new TreeSet<String>();
        long missing = 0, calls = 0, cacheUnknown = 0, knownRead = 0, knownWrite = 0;
        boolean estimated = false;
        for (var row :
                db.queryForList(
                        "SELECT"
                            + " actual_input_tokens,actual_output_tokens,cached_input_tokens,cache_write_input_tokens,cache_usage_status,price_snapshot"
                            + " FROM agent_model_usage WHERE run_id=?",
                        run)) {
            calls++;
            Long read = number(row, "cached_input_tokens"),
                    write = number(row, "cache_write_input_tokens");
            if (read != null) knownRead = Math.addExact(knownRead, read);
            if (write != null) knownWrite = Math.addExact(knownWrite, write);
            if (!"COMPLETE".equals(row.get("cache_usage_status"))) cacheUnknown++;
            try {
                var price = price(row);
                Long in = number(row, "actual_input_tokens"),
                        out = number(row, "actual_output_tokens");
                if (in == null || out == null || "INVALID".equals(row.get("cache_usage_status")))
                    throw unknown();
                var base = rate(price, "input_per_million");
                var readRate = rate(price, "cache_read_per_million");
                var writeRate = rate(price, "cache_write_per_million");
                if (read == null && readRate.compareTo(base) != 0
                        || write == null && writeRate.compareTo(base) != 0) throw unknown();
                var amount =
                        base.multiply(BigDecimal.valueOf(in))
                                .add(
                                        rate(price, "output_per_million")
                                                .multiply(BigDecimal.valueOf(out)));
                if (read != null)
                    amount = amount.add(readRate.subtract(base).multiply(BigDecimal.valueOf(read)));
                if (write != null)
                    amount =
                            amount.add(
                                    writeRate.subtract(base).multiply(BigDecimal.valueOf(write)));
                add(totals, versions, price, amount.movePointLeft(6));
            } catch (IllegalArgumentException failure) {
                missing++;
            }
        }
        long toolAttempts = 0, missingTools = 0;
        for (var row :
                db.queryForList(
                        "SELECT price_snapshot FROM agent_tool_usage WHERE run_id=?", run)) {
            toolAttempts++;
            try {
                var price = price(row);
                add(totals, versions, price, rate(price, "per_attempt"));
                estimated = true;
            } catch (IllegalArgumentException failure) {
                missingTools++;
            }
        }
        long recorded =
                db.queryForObject(
                        "SELECT COALESCE(SUM(attempts),0) FROM agent_tool_call WHERE run_id=?",
                        Long.class,
                        run);
        long historicalMissing = Math.max(0, recorded - toolAttempts);
        missingTools += historicalMissing;
        toolAttempts += historicalMissing;
        long unresolved =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=? AND status IN"
                                + " ('STARTED','UNKNOWN')",
                        Long.class,
                        run);
        boolean complete = terminal && missing == 0 && missingTools == 0 && unresolved == 0;
        var amounts = new TreeMap<String, String>();
        totals.forEach(
                (currency, amount) ->
                        amounts.put(currency, amount.stripTrailingZeros().toPlainString()));
        var result = new LinkedHashMap<String, Object>();
        result.put("scope", "recorded_model_and_tool_attempts");
        result.put("billing", false);
        result.put("complete", complete);
        result.put("quality", !complete ? "UNKNOWN" : estimated ? "ESTIMATED" : "CALCULATED");
        result.put("known_amounts", amounts);
        result.put("currency", totals.size() == 1 ? totals.firstKey() : null);
        result.put(
                "total_amount",
                complete && totals.size() == 1 ? amounts.get(totals.firstKey()) : null);
        result.put("price_versions", versions);
        result.put("model_calls", calls);
        result.put("unpriced_model_calls", missing);
        result.put("tool_attempts", toolAttempts);
        result.put("unpriced_tool_attempts", missingTools);
        result.put("unresolved_tool_outcomes", unresolved);
        result.put("cache_breakdown_complete", terminal && cacheUnknown == 0);
        result.put("cache_unknown_calls", cacheUnknown);
        result.put("known_cached_input_tokens", knownRead);
        result.put("known_cache_write_input_tokens", knownWrite);
        result.put("cached_input_tokens", terminal && cacheUnknown == 0 ? knownRead : null);
        result.put("cache_write_input_tokens", terminal && cacheUnknown == 0 ? knownWrite : null);
        return result;
    }

    private static Long number(Map<String, Object> row, String name) {
        return row.get(name) instanceof Number n ? n.longValue() : null;
    }

    private static JsonNode price(Map<String, Object> row) {
        try {
            if (!(row.get("price_snapshot") instanceof String s)) throw unknown();
            var price = JSON.readTree(s);
            if (!price.path("currency").asText().matches("[A-Z]{3}")
                    || price.path("version").asText().isBlank()) throw unknown();
            return price;
        } catch (java.io.IOException failure) {
            throw unknown();
        }
    }

    private static BigDecimal rate(JsonNode price, String key) {
        try {
            var n = new BigDecimal(price.path(key).asText());
            if (n.signum() < 0) throw unknown();
            return n;
        } catch (NumberFormatException failure) {
            throw unknown();
        }
    }

    private static void add(
            Map<String, BigDecimal> totals,
            Set<String> versions,
            JsonNode price,
            BigDecimal amount) {
        totals.merge(price.path("currency").asText(), amount, BigDecimal::add);
        versions.add(price.path("version").asText());
    }

    private static IllegalArgumentException unknown() {
        return new IllegalArgumentException("accounting component unknown");
    }
}
