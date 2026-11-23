package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiProblem;

import java.util.*;

/** Captures bounded immutable evidence and explicit CI gaps, never interprets gaps as success. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewCollector {
    public static final int MAX_SNAPSHOT_CHARACTERS = 4 * 1024 * 1024;
    final ReviewGitHub github;
    final ObjectMapper json;

    public ReviewCollector(ReviewGitHub github, ObjectMapper json) {
        this.github = github;
        this.json = json;
    }

    public List<JsonNode> collect(String repository) {
        String repo = ReviewStore.repository(repository);
        List<JsonNode> result = new ArrayList<>();
        long characters = 0;
        for (int page = 1; page <= 10; page++) {
            JsonNode items =
                    github.get(
                            "/repos/"
                                    + repo
                                    + "/issues?state=open&sort=updated&direction=desc&per_page=100&page="
                                    + page);
            if (!items.isArray()) throw new ApiProblem(502, "REVIEW_GITHUB_INVALID_ITEMS");
            for (JsonNode item : items) {
                JsonNode captured =
                        snapshot(
                                repo,
                                item.path("number").asLong(),
                                item.has("pull_request") ? "PR" : "ISSUE");
                characters += captured.toString().length();
                if (characters > 8L * 1024 * 1024)
                    throw new ApiProblem(409, "REVIEW_COLLECTION_BUDGET_EXCEEDED");
                result.add(captured);
            }
            if (items.size() < 100) return result;
        }
        throw new ApiProblem(409, "REVIEW_COLLECTION_WINDOW_INCOMPLETE");
    }

    /** Bounded normal lane; old imported identities stay read-only at admission. */
    public List<JsonNode> collectRecent(String repository,Runnable lease) {
        String repo=ReviewStore.repository(repository);
        JsonNode items=github.get("/repos/"+repo+"/issues?state=open&sort=updated&direction=desc&per_page=4&page=1");
        if(!items.isArray() || items.size()>4)throw new ApiProblem(502,"REVIEW_GITHUB_INVALID_ITEMS");
        List<JsonNode> result=new ArrayList<>();
        for(var item:items){
            lease.run();
            result.add(snapshot(repo,item.path("number").asLong(),item.has("pull_request")?"PR":"ISSUE"));
            lease.run();
        }
        return result;
    }

    public JsonNode snapshot(String repository, long number, String kind) {
        String repo = ReviewStore.repository(repository);
        if (number < 1 || number > Integer.MAX_VALUE || !Set.of("PR", "ISSUE").contains(kind))
            throw new ApiProblem(400, "INVALID_REVIEW_ITEM");
        String path = "/repos/" + repo + (kind.equals("PR") ? "/pulls/" : "/issues/") + number;
        JsonNode live = github.get(path);
        if (!live.path("number").isIntegralNumber()
                || live.path("number").asLong() != number
                || !Set.of("open", "closed").contains(live.path("state").asText())
                || "PR".equals(kind) && !live.path("merged").isBoolean())
            throw new ApiProblem(502, "REVIEW_INVALID_SOURCE_STATUS");
        ObjectNode s = json.createObjectNode();
        s.put("repository", repo)
                .put("number", number)
                .put("kind", kind)
                .put("title", live.path("title").asText())
                .put("body", live.path("body").asText())
                .put("author", live.path("user").path("login").asText())
                .put("state", live.path("state").asText())
                .put("updated_at", live.path("updated_at").asText());
        s.set(
                "labels",
                live.path("labels").isArray() ? live.path("labels") : json.createArrayNode());
        s.set("discussion", pages("/repos/" + repo + "/issues/" + number + "/comments"));
        if (kind.equals("PR")) {
            String head = ReviewStore.sha(live.path("head").path("sha").asText());
            String base = ReviewStore.sha(live.path("base").path("sha").asText());
            s.put("head_sha", head)
                    .put("base_sha", base)
                    .put("draft", live.path("draft").asBoolean())
                    .put("merged", live.path("merged").asBoolean())
                    .put("author_id", live.path("user").path("id").asLong());
            JsonNode files = pages(path + "/files", 30, live.path("changed_files").asInt(-1));
            s.set("files", files);
            s.set("reviews", pages(path + "/reviews"));
            s.set("review_comments", pages(path + "/comments"));
            boolean complete = files.size() == live.path("changed_files").asInt(-1);
            for (JsonNode f : files) complete &= ReviewPolicy.completePatch(f);
            // Do not mix a response from a different HEAD/base into an immutable event.
            JsonNode recheck = github.get(path);
            if (!head.equals(recheck.path("head").path("sha").asText())
                    || !base.equals(recheck.path("base").path("sha").asText()))
                throw new ApiProblem(409, "REVIEW_HEAD_CHANGED_DURING_COLLECTION");
            s.put("complete_diff", complete);
            s.set("ci", ci(repo, head));
            s.put(
                    "coverage",
                    "Captured GitHub patches/check metadata only. No local tests executed.");
        }
        if (s.toString().length() > MAX_SNAPSHOT_CHARACTERS - 5000)
            throw new ApiProblem(409, "REVIEW_EVIDENCE_BUDGET_EXCEEDED");
        return s;
    }

    String requireOpenHead(String repository, long number, String expectedHead) {
        String repo = ReviewStore.repository(repository);
        var live = github.get("/repos/" + repo + "/pulls/" + number);
        var base = live.path("base");
        String state = live.path("state").asText();
        if (!live.path("number").isIntegralNumber()
                || live.path("number").asLong() != number
                || !repo.equalsIgnoreCase(base.path("repo").path("full_name").asText())
                || !Set.of("open", "closed").contains(state)
                || !live.path("draft").isBoolean()
                || !live.path("merged").isBoolean())
            throw new ApiProblem(502, "REVIEW_INVALID_SOURCE_STATUS");
        if (!"open".equals(state) || live.path("merged").booleanValue())
            throw new ApiProblem(409, "REVIEW_SOURCE_CLOSED");
        if (live.path("draft").booleanValue()) throw new ApiProblem(409, "REVIEW_SOURCE_DRAFT");
        if (!expectedHead.equals(live.path("head").path("sha").asText()))
            throw new ApiProblem(409, "REVIEW_EXPECTED_HEAD_MISMATCH");
        return ReviewStore.sha(base.path("sha").asText());
    }

    private ArrayNode pages(String path) {
        return pages(path, 10, -1);
    }

    private ArrayNode pages(String path, int maxPages, int expected) {
        ArrayNode result = json.createArrayNode();
        for (int page = 1; page <= maxPages; page++) {
            JsonNode values = github.get(path + "?per_page=100&page=" + page);
            if (!values.isArray() || values.size() > 100)
                throw new ApiProblem(502, "REVIEW_GITHUB_INVALID_ITEMS");
            result.addAll((ArrayNode) values);
            if (result.toString().length() > MAX_SNAPSHOT_CHARACTERS)
                throw new ApiProblem(409, "REVIEW_EVIDENCE_BUDGET_EXCEEDED");
            if (values.size() < 100 || expected >= 0 && result.size() == expected) return result;
        }
        throw new ApiProblem(409, "REVIEW_EVIDENCE_PAGINATION_INCOMPLETE");
    }

    private ArrayNode ciPages(String path, String field) {
        ArrayNode result = json.createArrayNode();
        int total = -1;
        for (int page = 1; page <= 10; page++) {
            JsonNode response = github.get(path + "?per_page=100&page=" + page);
            JsonNode values = response.path(field);
            int count = response.path("total_count").asInt(-1);
            if (!values.isArray()
                    || values.size() > 100
                    || count < 0
                    || count > 1000
                    || total >= 0 && count != total)
                throw new ApiProblem(502, "REVIEW_CI_PAGINATION_INCOMPLETE");
            total = count;
            result.addAll((ArrayNode) values);
            if (result.size() == total) return result;
            if (values.size() < 100 || result.size() > total) break;
        }
        throw new ApiProblem(502, "REVIEW_CI_PAGINATION_INCOMPLETE");
    }

    private void failedRun(String repo, String head, JsonNode check, ArrayNode runs) {
        if (runs.size() >= 8
                || !"completed".equals(check.path("status").asText())
                || !Set.of("failure", "timed_out", "action_required", "startup_failure")
                        .contains(check.path("conclusion").asText())) return;
        var match =
                java.util.regex.Pattern.compile(
                                "https://github\\.com/"
                                        + java.util.regex.Pattern.quote(repo)
                                        + "/actions/runs/([1-9][0-9]{0,17})(?:/.*)?")
                        .matcher(check.path("details_url").asText());
        if (!match.matches()) return;
        long id = Long.parseLong(match.group(1));
        try {
            JsonNode run = github.get("/repos/" + repo + "/actions/runs/" + id);
            if (!head.equals(run.path("head_sha").asText())
                    || !run.path("run_attempt").isIntegralNumber()
                    || run.path("run_attempt").asInt() < 1
                    || !"completed".equals(run.path("status").asText())
                    || !Set.of("failure", "timed_out", "action_required", "startup_failure")
                            .contains(run.path("conclusion").asText())) return;
            runs.addObject()
                    .put("run_id", id)
                    .put("run_attempt", run.path("run_attempt").asInt())
                    .put("head_sha", head)
                    .put("name", check.path("name").asText())
                    .put("conclusion", run.path("conclusion").asText());
        } catch (ApiProblem unavailable) {
            // Failed checks remain failed even when diagnostics permissions are unavailable.
        }
    }

    /** Failure details are diagnostic evidence, not model-generated claims about CI execution. */
    public JsonNode ci(String repository, String head) {
        String repo = ReviewStore.repository(repository);
        ReviewStore.sha(head);
        ObjectNode result = json.createObjectNode();
        ArrayNode details = result.putArray("details");
        ArrayNode runs = result.putArray("failed_checks");
        boolean complete = true, passed = true, any = false, pending = false;
        try {
            JsonNode checks =
                    ciPages("/repos/" + repo + "/commits/" + head + "/check-runs", "check_runs");
            JsonNode statuses =
                    ciPages("/repos/" + repo + "/commits/" + head + "/status", "statuses");
            result.put("check_count", checks.size()).put("status_count", statuses.size());
            for (JsonNode c : checks) {
                boolean done = "completed".equals(c.path("status").asText());
                String conclusion = c.path("conclusion").asText();
                any |= done && "success".equals(conclusion);
                pending |= !done;
                boolean ok = done && Set.of("success", "neutral", "skipped").contains(conclusion);
                passed &= ok;
                if (!ok)
                    details.addObject()
                            .put("name", c.path("name").asText())
                            .put("status", c.path("status").asText())
                            .put("conclusion", conclusion)
                            .put("url", c.path("html_url").asText());
                if (!ok) failedRun(repo, head, c, runs);
            }
            for (JsonNode c : statuses) {
                String state = c.path("state").asText();
                any |= "success".equals(state);
                passed &= "success".equals(state);
                pending |= "pending".equals(state);
                if (!"success".equals(state))
                    details.addObject()
                            .put("name", c.path("context").asText())
                            .put("status", state)
                            .put("url", c.path("target_url").asText());
            }
        } catch (ApiProblem unavailable) {
            complete = false;
            passed = false;
            result.put("error_code", unavailable.code);
        }
        result.put("complete", complete)
                .put("passed", complete && passed && any)
                .put("pending", pending);
        result.put(
                "diagnosis",
                !complete
                        ? "CI_EVIDENCE_INCOMPLETE"
                        : pending
                                ? "CI_PENDING"
                                : passed && any
                                        ? "CI_PASSED"
                                        : any || !details.isEmpty()
                                                ? "CI_FAILED"
                                                : "CI_NOT_REPORTED");
        return result;
    }
}
