package org.streamagent.domain.routing;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

/** Pure, bounded rule evaluation. No model calls, authority grants, or input mutation. */
public final class RuleRouter {
    private RuleRouter() {}

    public enum Operator {
        EQUALS,
        EXISTS,
        COMMAND
    }

    public enum Outcome {
        SELECTED,
        NO_MATCH,
        AMBIGUOUS,
        UNAVAILABLE,
        NEEDS_INPUT,
        SHADOW_ONLY
    }

    public enum Source {
        EXPLICIT,
        RULE,
        DEFAULT,
        NONE
    }

    public record Target(String id, String version) {
        public Target {
            if (id == null
                    || !id.matches("[A-Za-z0-9_.-]{1,100}")
                    || version == null
                    || !version.matches("[A-Za-z0-9_.-]{1,32}"))
                throw new IllegalArgumentException("invalid route target");
        }

        public String key() {
            return id + "@" + version;
        }
    }

    public record Condition(String pointer, Operator operator, JsonNode value) {
        public Condition {
            if (pointer == null
                    || pointer.length() > 256
                    || !pointer.matches(
                            "/(?:text|task_type|channel|input(?:/[^~\\p{Cntrl}]{1,128}){0,8})")
                    || operator == null)
                throw new IllegalArgumentException("invalid route condition");
            if (operator == Operator.EXISTS) {
                if (value != null && !value.isNull())
                    throw new IllegalArgumentException("EXISTS has no value");
            } else if (value == null
                    || !value.isValueNode()
                    || value.isNull()
                    || value.toString().length() > 512)
                throw new IllegalArgumentException("scalar route value required");
            if (operator == Operator.COMMAND
                    && (!pointer.equals("/text")
                            || !value.isTextual()
                            || !value.textValue().matches("/[A-Za-z][A-Za-z0-9_-]{0,63}")))
                throw new IllegalArgumentException("invalid command rule");
            if (value != null) value = value.deepCopy();
        }

        @Override
        public JsonNode value() {
            return value == null ? null : value.deepCopy();
        }

        boolean matches(JsonNode envelope) {
            JsonNode actual = envelope.at(pointer);
            return switch (operator) {
                case EXISTS -> !actual.isMissingNode() && !actual.isNull();
                case EQUALS -> actual.equals(value);
                case COMMAND ->
                        actual.isTextual()
                                && command(actual.textValue().stripLeading(), value.textValue());
            };
        }

        private static boolean command(String text, String command) {
            return text.equals(command)
                    || text.startsWith(command)
                            && text.length() > command.length()
                            && Character.isWhitespace(text.charAt(command.length()));
        }
    }

    public record Rule(String id, int priority, List<Condition> all, Target target) {
        public Rule {
            if (id == null
                    || !id.matches("[A-Za-z0-9_-]{1,64}")
                    || priority < 0
                    || priority > 10000
                    || all == null
                    || all.isEmpty()
                    || all.size() > 8
                    || all.stream().anyMatch(Objects::isNull)
                    || target == null) throw new IllegalArgumentException("invalid route rule");
            all = List.copyOf(all);
        }
    }

    public record Policy(String id, String version, List<Rule> rules, Target defaultTarget) {
        public Policy {
            if (id == null
                    || !id.matches("[A-Za-z0-9_.-]{1,64}")
                    || version == null
                    || !version.matches("[A-Za-z0-9_.-]{1,32}")
                    || rules == null
                    || rules.size() > 64
                    || rules.stream().anyMatch(Objects::isNull))
                throw new IllegalArgumentException("invalid route policy");
            rules =
                    rules.stream()
                            .sorted(
                                    Comparator.comparingInt(Rule::priority)
                                            .reversed()
                                            .thenComparing(Rule::id))
                            .toList();
            if (rules.stream().map(Rule::id).distinct().count() != rules.size()
                    || rules.isEmpty() && defaultTarget == null)
                throw new IllegalArgumentException("duplicate or empty route rules");
        }

        public Set<Target> targets() {
            var result = new HashSet<Target>();
            rules.forEach(rule -> result.add(rule.target()));
            if (defaultTarget != null) result.add(defaultTarget);
            return Set.copyOf(result);
        }
    }

    public record Decision(
            Outcome outcome,
            Source source,
            Target target,
            List<String> ruleIds,
            String reason,
            List<String> missingFields) {
        public Decision {
            ruleIds = List.copyOf(ruleIds);
            missingFields = List.copyOf(missingFields);
        }

        public Decision needsInput(List<String> fields) {
            return new Decision(
                    Outcome.NEEDS_INPUT,
                    source,
                    target,
                    ruleIds,
                    "TARGET_INPUT_SCHEMA_INVALID",
                    fields);
        }
    }

    /** Syntactic candidates only; adapters must authorize them before returning a selection. */
    public static Set<Target> candidateTargets(Policy policy, JsonNode envelope) {
        var matches = matches(policy, envelope);
        if (matches.isEmpty())
            return policy.defaultTarget() == null ? Set.of() : Set.of(policy.defaultTarget());
        int priority = matches.getFirst().priority();
        var targets = new HashSet<Target>();
        for (var rule : matches) if (rule.priority() == priority) targets.add(rule.target());
        return Set.copyOf(targets);
    }

    private static List<Rule> matches(Policy policy, JsonNode envelope) {
        return policy.rules().stream()
                .filter(
                        rule ->
                                rule.all().stream()
                                        .allMatch(condition -> condition.matches(envelope)))
                .toList();
    }

    public static Decision decide(
            Policy policy, JsonNode envelope, Target explicit, Set<Target> authorized) {
        Objects.requireNonNull(policy);
        Objects.requireNonNull(envelope);
        Objects.requireNonNull(authorized);
        if (explicit != null)
            return authorized.contains(explicit)
                    ? selected(Source.EXPLICIT, explicit, List.of())
                    : unavailable(Source.EXPLICIT, List.of());
        var matches = matches(policy, envelope);
        // A matched specialized route must not silently downgrade to a generic target after
        // revocation.
        if (!matches.isEmpty()) {
            int priority = matches.getFirst().priority();
            var top = matches.stream().filter(rule -> rule.priority() == priority).toList();
            var permitted =
                    top.stream().filter(rule -> authorized.contains(rule.target())).toList();
            if (permitted.isEmpty())
                return unavailable(Source.RULE, top.stream().map(Rule::id).toList());
            var ids = permitted.stream().map(Rule::id).toList();
            var targets = permitted.stream().map(Rule::target).distinct().toList();
            if (targets.size() != 1)
                return new Decision(
                        Outcome.AMBIGUOUS,
                        Source.RULE,
                        null,
                        ids,
                        "MATCHING_TARGETS_REQUIRE_CLARIFICATION",
                        List.of("target"));
            return selected(Source.RULE, targets.getFirst(), ids);
        }
        if (policy.defaultTarget() != null)
            return authorized.contains(policy.defaultTarget())
                    ? selected(Source.DEFAULT, policy.defaultTarget(), List.of())
                    : unavailable(Source.DEFAULT, List.of());
        return new Decision(
                Outcome.NO_MATCH,
                Source.NONE,
                null,
                List.of(),
                "NO_AUTHORIZED_ROUTE_MATCH",
                List.of("target"));
    }

    private static Decision selected(Source source, Target target, List<String> rules) {
        return new Decision(Outcome.SELECTED, source, target, rules, "TARGET_SELECTED", List.of());
    }

    private static Decision unavailable(Source source, List<String> rules) {
        return new Decision(
                Outcome.UNAVAILABLE, source, null, rules, "ROUTE_TARGET_UNAVAILABLE", List.of());
    }
}
