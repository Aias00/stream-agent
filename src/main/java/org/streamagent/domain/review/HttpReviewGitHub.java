package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiProblem;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;

/** Bounded transport. Redirects and automatic POST retries are deliberately disabled. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class HttpReviewGitHub implements ReviewGitHub {
    @org.springframework.beans.factory.annotation.Value("${agent.review.github.publication-enabled:true}")
    private boolean publicationEnabled=true;
    @Value("${agent.local-execution.publication.enabled:false}") private boolean scopedRestoration;
    private final URI origin;
    private final boolean enabled;
    private final String token;
    private final ObjectMapper json;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

    public HttpReviewGitHub(
            ObjectMapper json,
            @Value("${agent.review.github.enabled:false}") boolean enabled,
            @Value("${agent.review.github.origin:https://api.github.com}") String origin,
            @Value("${agent.review.github.token:}") String token) {
        this.json = json;
        this.enabled = enabled;
        this.origin = URI.create(origin);
        this.token = token;
        String host = this.origin.getHost();
        if (host == null
                || this.origin.getUserInfo() != null
                || this.origin.getQuery() != null
                || this.origin.getFragment() != null
                || !SetOfOrigins.accept(this.origin))
            throw new IllegalArgumentException(
                    "GitHub origin must be HTTPS or a loopback HTTP mock");
    }

    private static class SetOfOrigins {
        static boolean accept(URI uri) {
            return "https".equals(uri.getScheme())
                    || "http".equals(uri.getScheme())
                            && java.util.Set.of("127.0.0.1", "::1", "[::1]")
                                    .contains(uri.getHost());
        }
    }

    @Override
    public JsonNode get(String path) {
        return request("GET", path, null);
    }

    @Override
    public JsonNode post(String path, JsonNode body) {
        if(!publicationEnabled) throw new ApiProblem(403,"REVIEW_PUBLICATION_GATED");
        if(scopedRestoration) {
            if(!origin.toString().replaceAll("/$", "").equals("https://api.github.com")
                    || !path.matches("/repos/(apache/shenyu|aias00/stream-agent)/pulls/[1-9][0-9]*/reviews")
                    || body==null || !ReviewNativePublication.ACTIONS.contains(body.path("event").asText())
                    || !body.path("commit_id").asText().matches("[a-f0-9]{40}|[a-f0-9]{64}"))
                throw new ApiProblem(403,"REVIEW_ORIGINAL_OUTBOUND_SCOPE_DENIED");
        }
        return request("POST", path, body);
    }

    private JsonNode request(String method, String path, JsonNode body) {
        if (!enabled) throw new ApiProblem(503, "REVIEW_GITHUB_DISABLED");
        if (!path.startsWith("/")
                || path.startsWith("//")
                || path.contains("..") && !path.matches(
                        "/repos/apache/shenyu/compare/(?:[a-f0-9]{40}|[a-f0-9]{64})\\.\\.\\.(?:[a-f0-9]{40}|[a-f0-9]{64})\\?per_page=1")
                || path.contains("#")
                || !(path.equals("/user") || path.startsWith("/repos/")))
            throw new ApiProblem(400, "INVALID_REVIEW_GITHUB_PATH");
        try {
            URI target = URI.create(origin.toString().replaceAll("/$", "") + path);
            var b =
                    HttpRequest.newBuilder(target)
                            .timeout(Duration.ofSeconds(15))
                            .header("Accept", "application/vnd.github+json")
                            .header("Cache-Control", "no-cache, no-store")
                            .header("X-GitHub-Api-Version", "2022-11-28")
                            .header("User-Agent", "stream-agent-review-business");
            if (!token.isBlank()) b.header("Authorization", "Bearer " + token);
            if (body == null) b.GET();
            else
                b.header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
            var response = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (var input = response.body()) {
                if (response.statusCode() < 200 || response.statusCode() >= 300)
                    throw new ApiProblem(
                            response.statusCode() == 403 ? 403 : 502,
                            response.statusCode() == 403
                                    ? "REVIEW_GITHUB_FORBIDDEN"
                                    : "REVIEW_GITHUB_HTTP_FAILURE");
                byte[] bytes = input.readNBytes(2 * 1024 * 1024 + 1);
                if (bytes.length > 2 * 1024 * 1024)
                    throw new ApiProblem(502, "REVIEW_GITHUB_RESPONSE_TOO_LARGE");
                var parser = json.getFactory().createParser(bytes);
                JsonNode result = json.readTree(parser);
                if (result == null || parser.nextToken() != null)
                    throw new ApiProblem(502, "REVIEW_GITHUB_INVALID_JSON");
                return result;
            }
        } catch (ApiProblem e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiProblem(502, "REVIEW_GITHUB_INTERRUPTED");
        } catch (Exception e) {
            throw new ApiProblem(502, "REVIEW_GITHUB_TRANSPORT_UNKNOWN");
        }
    }
}
