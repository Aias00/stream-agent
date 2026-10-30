package org.streamagent.sdk.v1;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.sdk.v1.ConformanceTest.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

class TransportConformanceTest {
  @TestFactory Stream<DynamicTest> allSharedTransportCases() throws Exception {
    var suite = suite();
    return cases(suite).stream().filter(c -> "transport".equals(c.get("kind")))
        .map(c -> DynamicTest.dynamicTest((String)c.get("id"), () -> execute(c, binding(suite))));
  }
  @SuppressWarnings("unchecked") private void execute(Map<String,Object> fixture, V1Protocol.Binding binding) throws Exception {
    var input = map(fixture.get("input")); var expect = map(fixture.get("expect"));
    var wire = (List<Map<String,Object>>) input.get("wire");
    var store = new MemoryStore(operation(map(input.get("operation")), binding));
    var durable = new DurableOperations(store, JSON);
    var requests = new ArrayList<Map<String,String>>();
    var count = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      try {
        int index = count.getAndIncrement();
        if (index >= wire.size()) { exchange.sendResponseHeaders(500, -1); return; }
        var step = wire.get(index); var response = map(step.get("response"));
        assertEquals(step.get("method"), exchange.getRequestMethod());
        assertEquals(step.get("path"), exchange.getRequestURI().toString());
        assertEquals("synthetic-secret", exchange.getRequestHeaders().getFirst("X-API-Key"));
        assertEquals("synthetic-space", exchange.getRequestHeaders().getFirst("X-Agent-Tenant"));
        assertEquals("synthetic-user", exchange.getRequestHeaders().getFirst("X-Agent-Subject"));
        var request = new java.util.HashMap<String,String>();
        request.put("method", exchange.getRequestMethod()); request.put("path", exchange.getRequestURI().toString());
        request.put("key", exchange.getRequestHeaders().getFirst("Idempotency-Key"));
        request.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        synchronized (requests) { requests.add(request); }
        if (step.get("headers") instanceof Map<?,?> headers) headers.forEach((k,v) ->
            assertEquals(v, exchange.getRequestHeaders().getFirst((String)k)));
        if (response.containsKey("network_error")) return;
        if (response.get("headers") instanceof Map<?,?> headers) headers.forEach((k,v) -> exchange.getResponseHeaders().set((String)k, (String)v));
        var bytes = new java.io.ByteArrayOutputStream();
        if (response.containsKey("chunks_hex")) for (String hex : (List<String>)response.get("chunks_hex")) bytes.writeBytes(HexFormat.of().parseHex(hex));
        else bytes.writeBytes(JSON.write(response.get("body")).getBytes(StandardCharsets.UTF_8));
        exchange.sendResponseHeaders(((Number)response.get("status")).intValue(), bytes.size());
        exchange.getResponseBody().write(bytes.toByteArray());
      } finally { exchange.close(); }
    });
    server.start();
    String action = null; ProtocolException failure = null; Object data = null;
    try (var http = new AgentHttp(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), true,
        "synthetic-secret", Duration.ofSeconds(1), 1048576)) {
      for (var step : wire) {
        var response = map(step.get("response"));
        String path = (String)step.get("path");
        if (path.contains("/events")) {
          long cursor = step.get("headers") instanceof Map<?,?> headers && headers.get("Last-Event-ID") != null
              ? V1Protocol.sequence(store.row.taskId(), (String)headers.get("Last-Event-ID")) : 0;
          boolean abort = response.containsKey("local_abort_after_frames");
          var body = new SseBody(frame -> abort);
          try { http.events(store.row.taskId(), cursor, store.row.identity(), Duration.ofSeconds(3), body).get(4, TimeUnit.SECONDS); }
          finally { body.cancel(); }
          if (abort) action = "PAUSED";
          continue;
        }
        var recovery = durable.resume("operation");
        String method = (String)step.get("method");
        if ("/api/v1/tasks".equals(path)) assertEquals(DurableOperations.Action.SUBMIT_SAME_KEY, recovery.action());
        byte[] payload = step.containsKey("body") ? JSON.write(map(input.get("operation")).get("request")).getBytes(StandardCharsets.UTF_8) : null;
        try {
          var received = http.request(method, path, payload,
              "/api/v1/tasks".equals(path) ? store.row.idempotencyKey() : null,
              store.row.identity(), Duration.ofSeconds(3)).get(4, TimeUnit.SECONDS);
          if (received.statusCode() == 403) { failure = new ProtocolException("AUTHORIZATION"); break; }
          var object = JSON.readObject(received.body());
          if (path.endsWith("/result")) data = durable.complete("operation", object, Map.class);
          else durable.accepted("operation", object);
        } catch (ExecutionException transportFailure) {
          if (!response.containsKey("network_error")) throw transportFailure;
          assertEquals(DurableOperations.Action.SUBMIT_SAME_KEY, durable.resume("operation").action());
        }
      }
      if (action == null) action = durable.resume("operation").action().name();
    } finally { server.stop(0); }
    assertEquals(expect.get("accepted"), failure == null);
    if (failure != null) assertEquals(expect.get("error"), failure.code());
    if (expect.containsKey("action")) assertEquals(expect.get("action"), action);
    if (expect.containsKey("task_id")) assertEquals(expect.get("task_id"), store.row.taskId());
    if (expect.containsKey("data")) assertEquals(expect.get("data"), data);
    assertEquals(((Number)expect.get("post_count")).longValue(), requests.stream().filter(r -> "POST".equals(r.get("method"))).count());
    if (expect.containsKey("remote_cancel_count")) assertEquals(((Number)expect.get("remote_cancel_count")).longValue(), requests.stream().filter(r -> r.get("path").endsWith("/cancel")).count());
    if (expect.containsKey("distinct_idempotency_keys")) assertEquals(((Number)expect.get("distinct_idempotency_keys")).longValue(), requests.stream().map(r -> r.get("key")).distinct().count());
    if (expect.containsKey("distinct_request_bodies")) assertEquals(((Number)expect.get("distinct_request_bodies")).longValue(), requests.stream().map(r -> r.get("body")).distinct().count());
    assertEquals(wire.size(), count.get());
  }
}
