package org.streamagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.streamagent.domain.execution.*;
import org.streamagent.worker.engine.RunModelProxy;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Host fixture only: exact packaged proxy, synthetic loopback peer, no production grants/DB. */
public final class ProxyErrorPathProbe {
    public static void main(String[] args) throws Exception {
        var json = new ObjectMapper();
        var results = new ArrayList<Map<String, Object>>();
        for (String scenario : List.of("success", "empty_eof", "sse_error", "after_headers_abort", "http429")) {
            var upstream = HttpServer.create().host("127.0.0.1").port(0)
                    .route(routes -> routes.post("/v1/chat/completions", (request, response) -> {
                        if (scenario.equals("http429")) return response.status(429).sendString(Mono.just("fixture"));
                        response.status(200).header("Content-Type", "text/event-stream");
                        if (scenario.equals("after_headers_abort"))
                            return response.sendHeaders().then(response.sendString(Flux.concat(
                                    Mono.just(": fixture\n\n"),
                                    Mono.delay(Duration.ofMillis(50)).then(Mono.error(new IllegalStateException("fixture_abort")))))
                                    .then());
                        String body = scenario.equals("success")
                                ? "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                                : scenario.equals("sse_error")
                                        ? "data: {\"error\":{\"message\":\"fixture\"}}\n\n"
                                        : ": fixture\n\n";
                        return response.sendString(Mono.just(body));
                    })).bindNow();
            try (var proxy = new RunModelProxy(json)) {
                var context = new ExecutionContext("fixture", "fixture", 1, "", new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5), () -> {});
                try (var grant = proxy.grant(context, new RunModelProxy.Target(
                        URI.create("http://127.0.0.1:" + upstream.port() + "/v1/chat/completions"),
                        "fixture", "fixture"))) {
                    var request = HttpRequest.newBuilder(URI.create(grant.baseUrl() + "/chat/completions"))
                            .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + grant.token())
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString("{\"model\":\"fixture\",\"stream\":true,\"messages\":[]}"))
                            .build();
                    try (var client = HttpClient.newHttpClient()) {
                        var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
                        boolean complete = true;
                        byte[] body = new byte[0];
                        try (var input = response.body()) { body = input.readNBytes(4096); }
                        catch (java.io.IOException failure) { complete = false; }
                        boolean finish = new String(body, java.nio.charset.StandardCharsets.UTF_8).contains("finish_reason");
                        if (response.statusCode() != (scenario.equals("http429") ? 429 : 200)) throw new AssertionError();
                        if (scenario.equals("success") && (!finish || !complete)) throw new AssertionError();
                        if (scenario.equals("after_headers_abort") && !complete)
                            throw new AssertionError("expected proxy to mask injected post-header failure as complete EOF");
                        if (!scenario.equals("success") && finish) throw new AssertionError();
                        results.add(Map.of("scenario", scenario, "status", response.statusCode(),
                                "http_body_completed", complete, "finish_marker_seen", finish));
                    }
                }
            } finally { upstream.disposeNow(); }
        }
        System.out.println(json.writeValueAsString(Map.of("passed", true,
                "scope", "exact packaged proxy; loopback fixtures; no accounting/DB path; not live cause proof",
                "results", results)));
    }
}
