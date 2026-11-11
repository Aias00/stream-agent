package org.streamagent.worker.tools.examples;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.infrastructure.http.BoundedHttp;
import org.streamagent.worker.tools.ToolRegistry;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Set;

/**
 * Reference service-to-service adapter. Business resource ACLs remain the upstream's
 * responsibility.
 */
public final class ReferenceBusinessClient implements AutoCloseable {
    private final URI base;
    private final String token;
    private final ObjectMapper json;
    private final HttpClient http;

    public ReferenceBusinessClient(String baseUrl, String serviceToken, ObjectMapper json) {
        base = URI.create(baseUrl);
        boolean loopback =
                Set.of("localhost", "127.0.0.1", "[::1]")
                        .contains(base.getHost() == null ? "" : base.getHost());
        if (base.getHost() == null
                || !("https".equals(base.getScheme())
                        || "http".equals(base.getScheme()) && loopback)
                || base.getPort() == 0
                || base.getPort() > 65535
                || base.getRawUserInfo() != null
                || base.getRawQuery() != null
                || base.getRawFragment() != null
                || !(base.getPath().isEmpty() || base.getPath().equals("/")))
            throw new IllegalArgumentException(
                    "business endpoint requires an HTTPS origin or loopback HTTP origin");
        if (serviceToken == null
                || serviceToken.isBlank()
                || serviceToken.length() > 4096
                || serviceToken.codePoints().anyMatch(c -> c < 33 || c > 126))
            throw new IllegalArgumentException("business service token required");
        token = serviceToken;
        this.json = json;
        http =
                HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .followRedirects(HttpClient.Redirect.NEVER)
                        .build();
    }

    public JsonNode call(
            ToolRegistry.Invocation context, String path, JsonNode body, boolean writes)
            throws Exception {
        return send(context, path, body, writes, writes ? context.callId() : null);
    }

    public JsonNode applyTicketOperation(ToolRegistry.Invocation context, String operationId)
            throws Exception {
        return send(
                context,
                "/tickets/add-note",
                json.createObjectNode().put("operation_id", operationId),
                true,
                operationId);
    }

    public JsonNode scenarioOperation(
            ToolRegistry.Invocation context, String operation, String kind, boolean writes)
            throws Exception {
        var body =
                json.createObjectNode().put("operation_id", operation).put("expected_kind", kind);
        return send(
                context,
                writes ? "/scenarios/apply" : "/scenarios/get",
                body,
                writes,
                writes ? operation : null);
    }

    private JsonNode send(
            ToolRegistry.Invocation context,
            String path,
            JsonNode body,
            boolean writes,
            String idempotencyKey)
            throws Exception {
        if (context.tenantId() == null
                || context.tenantId().isBlank()
                || context.userId() == null
                || context.userId().isBlank())
            throw new ToolFailure("business_identity_required", false);
        if (!Set.of(
                        "/knowledge/search",
                        "/tickets/get",
                        "/tickets/add-note",
                        "/operations/get",
                        "/scenarios/get",
                        "/scenarios/apply")
                .contains(path))
            throw new IllegalArgumentException("unsupported reference business endpoint");
        var request =
                HttpRequest.newBuilder(base.resolve(path))
                        .header("Authorization", "Bearer " + token)
                        .header("X-Business-Tenant", context.tenantId())
                        .header("X-Business-User", context.userId())
                        .header("Content-Type", "application/json");
        if (writes)
            request.header("Idempotency-Key", idempotencyKey)
                    .header("X-Tool-Call-Id", context.callId());
        String payload = json.writeValueAsString(body);
        context.checkActive();
        long timeout = Math.min(5000, context.remainingMs());
        var response =
                BoundedHttp.send(
                        http,
                        request.timeout(Duration.ofMillis(timeout))
                                .POST(HttpRequest.BodyPublishers.ofString(payload))
                                .build(),
                        timeout,
                        16384);
        int status = response.statusCode();
        if (Set.of(400, 401, 403, 404, 409, 422).contains(status))
            throw new ToolFailure("business_request_rejected", false);
        if (status < 200 || status >= 300) throw new ToolFailure("upstream_unavailable", writes);
        try {
            var value = json.readTree(response.body());
            if (value == null || !value.isObject()) throw new IllegalArgumentException();
            return value;
        } catch (Exception invalid) {
            throw new ToolFailure("business_response_invalid", writes);
        }
    }

    @Override
    public void close() {
        http.close();
    }
}
