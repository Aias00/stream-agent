package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.domain.access.ApiProblem;

import java.util.*;
import java.util.regex.Pattern;

/** Deterministic business gates, independent of the model's assertion that evidence is complete. */
public final class ReviewPolicy {
    private ReviewPolicy() {}

    public record Decision(String action, String reason) {}

    public static void validate(JsonNode result) {
        if (!result.isObject()
                || !Set.of("RECOMMENDATION", "NEEDS_INPUT")
                        .contains(result.path("decision").asText())
                || result.path("summary").asText().isBlank()
                || !result.path("evidence").isArray()
                || !result.path("next_steps").isArray()
                || "NEEDS_INPUT".equals(result.path("decision").asText())
                        && result.path("question").asText().isBlank())
            throw new ApiProblem(422, "INVALID_REVIEW_RESULT");
        if (!result.has("review_verdict")) return; // legacy results remain advice only
        String verdict = result.path("review_verdict").asText();
        JsonNode findings = result.path("blocking_findings");
        if (!Set.of("PASS", "NEEDS_CHANGES", "INCONCLUSIVE").contains(verdict)
                || result.path("review_reason").asText().isBlank()
                || !findings.isArray()
                || findings.size() > 4
                || "PASS".equals(verdict)
                        && (!findings.isEmpty()
                                || !"RECOMMENDATION".equals(result.path("decision").asText()))
                || "NEEDS_CHANGES".equals(verdict) && findings.isEmpty())
            throw new ApiProblem(422, "INVALID_REVIEW_RESULT");
        for (JsonNode f : findings) {
            if (!f.path("line").isIntegralNumber()
                    || f.path("line").asLong() < 1
                    || !Set.of("LEFT", "RIGHT").contains(f.path("side").asText())
                    || !Set.of("HIGH", "CRITICAL").contains(f.path("severity").asText())
                    || f.path("path").asText().isBlank()
                    || f.path("message").asText().isBlank())
                throw new ApiProblem(422, "INVALID_REVIEW_FINDING");
        }
    }

    public static boolean completePatch(JsonNode file) {
        if (!file.path("patch").isTextual()
                || !file.path("additions").isIntegralNumber()
                || !file.path("deletions").isIntegralNumber()) return false;
        long plus = 0, minus = 0;
        boolean hunk = false;
        for (String line : file.path("patch").asText().split("\n")) {
            if (line.startsWith("@@")) hunk = true;
            else if (hunk && line.startsWith("+")) plus++;
            else if (hunk && line.startsWith("-")) minus++;
        }
        return hunk
                && plus == file.path("additions").asLong()
                && minus == file.path("deletions").asLong();
    }

    public static boolean anchored(JsonNode finding, JsonNode files) {
        var header = Pattern.compile("^@@ -(\\d+)(?:,\\d+)? \\+(\\d+)(?:,\\d+)? @@.*");
        for (JsonNode f : files) {
            if (!finding.path("path")
                    .asText()
                    .equals(f.path("filename").asText(f.path("path").asText()))) continue;
            long old = -1, current = -1;
            for (String line : f.path("patch").asText().split("\n")) {
                var match = header.matcher(line);
                if (match.matches()) {
                    old = Long.parseLong(match.group(1));
                    current = Long.parseLong(match.group(2));
                    continue;
                }
                if (old < 0 || line.isEmpty() || line.startsWith("\\")) continue;
                char ch = line.charAt(0);
                long target = finding.path("line").asLong();
                if ("RIGHT".equals(finding.path("side").asText())
                        && (ch == '+' || ch == ' ')
                        && target == current) return true;
                if ("LEFT".equals(finding.path("side").asText())
                        && (ch == '-' || ch == ' ')
                        && target == old) return true;
                if (ch == '+' || ch == ' ') current++;
                if (ch == '-' || ch == ' ') old++;
            }
        }
        return false;
    }

    /**
     * Two-SHA resource comparisons must exactly match captured PR patches before they replace them.
     */
    public static boolean pinnedDiffMatches(JsonNode files, String diff) {
        Map<String, String> patches = new LinkedHashMap<>();
        String oldPath = null, path = null;
        StringBuilder patch = new StringBuilder();
        boolean hunk = false;
        for (String line : diff.split("\n", -1)) {
            if (line.startsWith("diff --git ")) {
                if (path != null && !patch.isEmpty())
                    patches.put(path, trimNewline(patch.toString()));
                oldPath = null;
                path = null;
                patch.setLength(0);
                hunk = false;
            } else if (!hunk && line.startsWith("--- a/")) oldPath = line.substring(6);
            else if (!hunk && line.startsWith("+++ b/")) path = line.substring(6);
            else if (!hunk && line.equals("+++ /dev/null")) path = oldPath;
            else if (line.startsWith("@@ ")) {
                hunk = true;
                patch.append(line).append('\n');
            } else if (hunk && !line.isEmpty() && "+- \\".indexOf(line.charAt(0)) >= 0)
                patch.append(line).append('\n');
        }
        if (path != null && !patch.isEmpty()) patches.put(path, trimNewline(patch.toString()));
        if (patches.size() != files.size()) return false;
        for (var file : files) {
            String captured = file.path("patch").asText();
            if (!completePatch(file)
                    || !trimNewline(captured).equals(patches.get(file.path("filename").asText())))
                return false;
        }
        return !patches.isEmpty();
    }

    private static String trimNewline(String text) {
        while (text.endsWith("\n")) text = text.substring(0, text.length() - 1);
        return text;
    }

    public static Decision decide(
            JsonNode result,
            JsonNode snapshot,
            JsonNode live,
            JsonNode ci,
            long actor,
            String mode) {
        validate(result);
        if (!"RECOMMENDATION".equals(result.path("decision").asText()))
            throw new ApiProblem(409, "REVIEW_REQUIRES_INPUT");
        if (!"open".equals(live.path("state").asText()) || live.path("merged").asBoolean())
            throw new ApiProblem(409, "REVIEW_PR_CLOSED");
        if (!snapshot.path("head_sha").asText().equals(live.path("head").path("sha").asText()))
            throw new ApiProblem(409, "REVIEW_HEAD_CHANGED");
        if (!snapshot.path("base_sha").asText().equals(live.path("base").path("sha").asText()))
            throw new ApiProblem(409, "REVIEW_BASE_CHANGED");
        if ("advice_only".equals(mode)) throw new ApiProblem(403, "REVIEW_ADVICE_ONLY");
        if ("comment_only".equals(mode)) return new Decision("COMMENT", "CONFIGURED_COMMENT_ONLY");
        if (snapshot.has("diff_delivery_complete")
                && !snapshot.path("diff_delivery_complete").asBoolean())
            return new Decision("COMMENT", "DIFF_DELIVERY_INCOMPLETE");
        if (!snapshot.path("head_sha").asText().equals(result.path("reviewed_head").asText()))
            return new Decision("COMMENT", "REVIEW_EVIDENCE_MISSING");
        if (live.path("draft").asBoolean()) return new Decision("COMMENT", "DRAFT_PR");
        long author = live.path("user").path("id").asLong();
        if (actor <= 0 || author <= 0 || author == actor)
            return new Decision("COMMENT", "SELF_REVIEW_NOT_ALLOWED");
        switch (result.path("review_verdict").asText()) {
            case "PASS":
                boolean complete =
                        snapshot.path("complete_diff").asBoolean()
                                && !snapshot.path("files").isEmpty();
                for (JsonNode f : snapshot.path("files")) complete &= completePatch(f);
                if (!complete) return new Decision("COMMENT", "INCOMPLETE_DIFF");
                if (!snapshot.path("ci").path("passed").asBoolean()
                        || !ci.path("passed").asBoolean())
                    return new Decision("COMMENT", "CI_NOT_PASSED");
                if (!live.path("mergeable").isBoolean() || !live.path("mergeable").asBoolean())
                    return new Decision("COMMENT", "MERGEABILITY_NOT_CONFIRMED");
                return new Decision("APPROVE", "EXPLICIT_PASS");
            case "NEEDS_CHANGES":
                for (JsonNode f : result.path("blocking_findings"))
                    if (!anchored(f, snapshot.path("files")))
                        return new Decision("COMMENT", "FINDING_NOT_VERIFIED");
                return new Decision("REQUEST_CHANGES", "VERIFIED_BLOCKING_FINDINGS");
            default:
                return new Decision("COMMENT", "INCONCLUSIVE_REVIEW");
        }
    }
}
