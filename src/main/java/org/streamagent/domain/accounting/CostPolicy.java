package org.streamagent.domain.accounting;

import com.fasterxml.jackson.databind.*;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;

/**
 * Trusted deployment price book. Immutable version, frozen into every admitted call; never an
 * authorization or budget.
 */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
@org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization
public final class CostPolicy {
    private final Map<String, String> models = new HashMap<>(), tools = new HashMap<>();

    public CostPolicy(
            JdbcTemplate db, @Value("${agent.observability.cost-policy-file:}") String file)
            throws Exception {
        if (file == null || file.isBlank()) return;
        Path path = Path.of(file);
        if (Files.size(path) > 65536) throw invalid();
        var json =
                new ObjectMapper(
                                com.fasterxml.jackson.core.JsonFactory.builder()
                                        .enable(
                                                com.fasterxml.jackson.core.StreamReadFeature
                                                        .STRICT_DUPLICATE_DETECTION)
                                        .streamReadConstraints(
                                                com.fasterxml.jackson.core.StreamReadConstraints
                                                        .builder()
                                                        .maxNestingDepth(12)
                                                        .maxStringLength(4096)
                                                        .build())
                                        .build())
                        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        JsonNode policy = json.readTree(Files.readString(path));
        fields(policy, Set.of("version", "currency", "models", "tools"));
        String version = policy.path("version").asText(),
                currency = policy.path("currency").asText();
        if (!version.matches("[A-Za-z0-9_.:-]{1,64}") || !currency.matches("[A-Z]{3}"))
            throw invalid();
        java.util.Currency.getInstance(currency);
        for (String list : List.of("models", "tools"))
            if (!policy.path(list).isArray() || policy.path(list).size() > 128) throw invalid();
        for (var row : policy.path("models")) {
            fields(
                    row,
                    Set.of(
                            "route",
                            "model",
                            "kind",
                            "input_per_million",
                            "output_per_million",
                            "cache_read_per_million",
                            "cache_write_per_million"));
            String route = row.path("route").asText(),
                    model = row.path("model").asText(),
                    kind = row.path("kind").asText();
            if (!route.matches("[A-Za-z0-9_-]{1,64}")
                    || !model.matches("[A-Za-z0-9][A-Za-z0-9_./:@+\\-]{0,199}")
                    || !Set.of("chat", "asr", "tts").contains(kind)) throw invalid();
            var snapshot =
                    json.createObjectNode()
                            .put("version", version)
                            .put("currency", currency)
                            .put("basis", "CONFIGURED_RATE");
            for (String rate :
                    List.of(
                            "input_per_million",
                            "output_per_million",
                            "cache_read_per_million",
                            "cache_write_per_million"))
                snapshot.put(rate, decimal(row.get(rate)).toPlainString());
            if (models.put(route + "\n" + model + "\n" + kind, snapshot.toString()) != null)
                throw invalid();
        }
        for (var row : policy.path("tools")) {
            fields(row, Set.of("name", "per_attempt"));
            String name = row.path("name").asText();
            if (!name.matches("[A-Za-z0-9_-]{1,64}")) throw invalid();
            String snapshot =
                    json.createObjectNode()
                            .put("version", version)
                            .put("currency", currency)
                            .put("basis", "ESTIMATED_FIXED_ATTEMPT")
                            .put("per_attempt", decimal(row.get("per_attempt")).toPlainString())
                            .toString();
            if (tools.put(name, snapshot) != null) throw invalid();
        }
        String body = policy.toString(), hash = org.streamagent.domain.context.TextTerms.hash(body);
        try {
            db.update(
                    "INSERT INTO agent_cost_policy VALUES(?,?,?,?)",
                    version,
                    hash,
                    body,
                    org.streamagent.infrastructure.persistence.DatabaseClock.now(db));
        } catch (org.springframework.dao.DuplicateKeyException existing) {
        }
        String saved =
                db.queryForObject(
                        "SELECT fingerprint FROM agent_cost_policy WHERE policy_version=?",
                        String.class,
                        version);
        if (!hash.equals(saved))
            throw new IllegalArgumentException("cost policy version is immutable");
    }

    public String model(String route, String model, String kind) {
        return models.get(route + "\n" + model + "\n" + kind);
    }

    public String tool(String name) {
        return tools.get(name);
    }

    private static void fields(JsonNode value, Set<String> allowed) {
        if (value == null || !value.isObject()) throw invalid();
        value.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!allowed.contains(k)) throw invalid();
                        });
    }

    private static BigDecimal decimal(JsonNode value) {
        if (value == null || !(value.isTextual() || value.isNumber())) throw invalid();
        try {
            var n = new BigDecimal(value.asText());
            if (n.signum() < 0
                    || n.scale() > 12
                    || n.precision() > 24
                    || n.compareTo(new BigDecimal("1000000000")) > 0) throw invalid();
            return n;
        } catch (NumberFormatException invalid) {
            throw invalid();
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid cost policy");
    }
}
