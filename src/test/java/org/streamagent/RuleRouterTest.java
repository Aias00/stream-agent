package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.routing.RuleRouter;
import org.streamagent.domain.routing.RuleRouter.*;

import java.util.*;

class RuleRouterTest {
    final Target review = new Target("review", "1"), general = new Target("general", "1");

    Condition eq(String pointer, String value) {
        return new Condition(pointer, Operator.EQUALS, ApiPlatformTest.JSON.valueToTree(value));
    }

    Rule rule(String id, int priority, Target target, Condition... conditions) {
        return new Rule(id, priority, List.of(conditions), target);
    }

    @Test
    void explicitThenPriorityRulesThenDefaultAndCommandBoundary() {
        var policy =
                new Policy(
                        "main",
                        "1",
                        List.of(
                                rule("structured", 100, review, eq("/task_type", "review")),
                                rule(
                                        "command",
                                        50,
                                        review,
                                        new Condition(
                                                "/text",
                                                Operator.COMMAND,
                                                ApiPlatformTest.JSON.valueToTree("/review")))),
                        general);
        var input =
                ApiPlatformTest.JSON.valueToTree(
                        Map.of(
                                "text",
                                "/review https://example.test/pr/1",
                                "task_type",
                                "review",
                                "input",
                                Map.of()));
        var result = RuleRouter.decide(policy, input, null, Set.of(review, general));
        assertEquals(Source.RULE, result.source());
        assertEquals(List.of("structured"), result.ruleIds());
        assertEquals(
                general,
                RuleRouter.decide(policy, input, general, Set.of(review, general)).target());
        input = ApiPlatformTest.JSON.valueToTree(Map.of("text", "/reviewing something"));
        assertEquals(
                Source.DEFAULT,
                RuleRouter.decide(policy, input, null, Set.of(review, general)).source());
        input = ApiPlatformTest.JSON.valueToTree(Map.of("text", "Explain how /review works"));
        assertEquals(
                general, RuleRouter.decide(policy, input, null, Set.of(review, general)).target());
    }

    @Test
    void equalPriorityConflictsClarifyButSameTargetMatchesCoalesce() {
        var a = rule("a", 1, review, eq("/task_type", "review"));
        var b = rule("b", 1, general, eq("/task_type", "review"));
        var envelope = ApiPlatformTest.JSON.valueToTree(Map.of("task_type", "review"));
        assertEquals(
                Outcome.AMBIGUOUS,
                RuleRouter.decide(
                                new Policy("main", "1", List.of(b, a), null),
                                envelope,
                                null,
                                Set.of(review, general))
                        .outcome());
        var same = rule("b", 1, review, eq("/task_type", "review"));
        assertEquals(
                List.of("a", "b"),
                RuleRouter.decide(
                                new Policy("main", "1", List.of(same, a), null),
                                envelope,
                                null,
                                Set.of(review))
                        .ruleIds());
    }

    @Test
    void unavailableSpecializedRouteNeverFallsBackToGenericAndRulesCannotGrant() {
        var policy =
                new Policy(
                        "main",
                        "1",
                        List.of(rule("a", 1, review, eq("/task_type", "review"))),
                        general);
        var input = ApiPlatformTest.JSON.valueToTree(Map.of("task_type", "review"));
        assertEquals(
                Outcome.UNAVAILABLE,
                RuleRouter.decide(policy, input, null, Set.of(general)).outcome());
        assertEquals(
                Outcome.UNAVAILABLE,
                RuleRouter.decide(policy, input, review, Set.of(general)).outcome());
        assertEquals(
                Outcome.NO_MATCH,
                RuleRouter.decide(
                                new Policy("main", "1", policy.rules(), null),
                                ApiPlatformTest.JSON.createObjectNode(),
                                null,
                                Set.of(review))
                        .outcome());
    }

    @Test
    void nestedExactFieldsAreTypedAndRulesAreBoundedWithoutRegex() {
        var policy =
                new Policy(
                        "main",
                        "1",
                        List.of(
                                rule(
                                        "nested",
                                        1,
                                        review,
                                        eq("/input/repository", "apache/shenyu"))),
                        null);
        assertEquals(
                Outcome.SELECTED,
                RuleRouter.decide(
                                policy,
                                ApiPlatformTest.JSON.valueToTree(
                                        Map.of("input", Map.of("repository", "apache/shenyu"))),
                                null,
                                Set.of(review))
                        .outcome());
        assertThrows(
                IllegalArgumentException.class,
                () -> new Condition("/credentials", Operator.EXISTS, null));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new Condition(
                                "/text", Operator.COMMAND, ApiPlatformTest.JSON.valueToTree(".*")));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new Policy(
                                "main",
                                "1",
                                List.of(policy.rules().getFirst(), policy.rules().getFirst()),
                                null));
    }
}
