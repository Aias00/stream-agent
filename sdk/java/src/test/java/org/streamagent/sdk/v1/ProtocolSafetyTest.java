package org.streamagent.sdk.v1;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.sdk.v1.ConformanceTest.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ProtocolSafetyTest {
  @Test void redirectsNeverSendCredentialsToAnotherOrigin() throws Exception {
    var leaked = new AtomicInteger();
    var target = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    target.createContext("/", e -> { leaked.incrementAndGet(); e.sendResponseHeaders(200, -1); e.close(); }); target.start();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", e -> {
      e.getResponseHeaders().set("Location", "http://127.0.0.1:" + target.getAddress().getPort() + "/secret");
      e.sendResponseHeaders(302, -1); e.close();
    }); server.start();
    try (var http = http(server, 1024)) {
      assertEquals(302, http.request("GET", "/api/v1/tasks", null, null, V1Protocol.Identity.application(),
          Duration.ofSeconds(1)).get(2, TimeUnit.SECONDS).statusCode());
      assertEquals(0, leaked.get());
    } finally { server.stop(0); target.stop(0); }
  }

  @Test void invalidOriginsAndPathsAreRejectedBeforeIo() throws Exception {
    for (String url : List.of("http://example.com", "https://user:secret@example.com", "https://example.com/path", "https://example.com?key=secret")) {
      assertThrows(ProtocolException.class, () -> AgentHttp.origin(url, true));
    }
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    try (var http = http(server, 1024)) {
      for (String path : List.of("//evil.invalid", "/api/v1/../admin", "/api/v1/tasks%2f..%2fadmin", "/api/v1/tasks?key=bad", "/api/v1/tasks/../../x")) {
        assertThrows(ProtocolException.class, () -> http.request("GET", path, null, null, V1Protocol.Identity.application(), Duration.ofSeconds(1)));
      }
      assertThrows(ProtocolException.class, () -> new V1Protocol.Identity(null, null));
      assertThrows(ProtocolException.class, () -> http.request("GET", "/api/v1/tasks", null, null, null, Duration.ofSeconds(1)));
    } finally { server.stop(0); }
  }

  @Test void explicitApplicationScopeOmitsUserHeadersAndRotatedKeyDoesNotChangeStore() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    var keys = new java.util.ArrayList<String>();
    server.createContext("/", e -> {
      keys.add(e.getRequestHeaders().getFirst("X-API-Key"));
      assertNull(e.getRequestHeaders().getFirst("X-Agent-Tenant"));
      assertNull(e.getRequestHeaders().getFirst("X-Agent-Subject"));
      e.sendResponseHeaders(200, 2); e.getResponseBody().write("{}".getBytes()); e.close();
    }); server.start();
    try {
      for (String key : List.of("first-secret", "rotated-secret")) {
        try (var http = new AgentHttp(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), true, key, Duration.ofSeconds(1), 1024)) {
          http.request("GET", "/api/v1/tasks", null, null, V1Protocol.Identity.application(), Duration.ofSeconds(1)).get(2, TimeUnit.SECONDS);
        }
      }
      assertEquals(List.of("first-secret", "rotated-secret"), keys);
    } finally { server.stop(0); }
  }

  @Test void responseBudgetAndBodyDeadlineCancelWithoutUnboundedRead() throws Exception {
    var gate = new CountDownLatch(1);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/v1/tasks", e -> {
      try {
        if (e.getRequestHeaders().getFirst("Idempotency-Key") != null) {
          e.sendResponseHeaders(200, 0); e.getResponseBody().write('x'); e.getResponseBody().flush();
          gate.await(3, TimeUnit.SECONDS);
        } else { e.sendResponseHeaders(200, 2048); e.getResponseBody().write(new byte[2048]); }
      } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
      finally { e.close(); }
    }); server.start();
    try (var http = http(server, 1024)) {
      assertThrows(ExecutionException.class, () -> http.request("GET", "/api/v1/tasks", null, null,
          V1Protocol.Identity.application(), Duration.ofSeconds(1)).get(2, TimeUnit.SECONDS));
      long start = System.nanoTime();
      assertThrows(ExecutionException.class, () -> http.request("POST", "/api/v1/tasks", "{}".getBytes(), "intent",
          V1Protocol.Identity.application(), Duration.ofMillis(150)).get(2, TimeUnit.SECONDS));
      assertTrue(System.nanoTime() - start < Duration.ofSeconds(2).toNanos());
    } finally { gate.countDown(); server.stop(0); }
  }

  @Test void subscriberBackpressureStopsWhenHostCommitFails() {
    var subscription = new Subscription();
    var body = new SseBody(frame -> { throw new ProtocolException("COMMIT_FAILED"); });
    body.onSubscribe(subscription);
    body.onNext(List.of(ByteBuffer.wrap("data: x\n\n".getBytes())));
    assertEquals(1, subscription.requested);
    assertTrue(subscription.cancelled);
    assertTrue(body.getBody().toCompletableFuture().isCompletedExceptionally());
  }

  @Test void durableAdapterCannotReturnWrongIdentityOrCursor() throws Exception {
    var suite = suite();
    var operation = operation(map(cases(suite).stream().filter(c -> "unknown-submission-retains-key".equals(c.get("id"))).findFirst().orElseThrow().get("input")), binding(suite));
    var store = new MemoryStore(operation) {
      @Override public Operation accepted(String id, V1Protocol.TaskReceipt receipt) {
        var value = super.accepted(id, receipt);
        return new Operation(value.operationId(), value.idempotencyKey(), value.binding(),
            new V1Protocol.Identity("foreign", "owner"), value.taskId(), value.status(), value.resultValidation(),
            value.resultJson(), value.committedSequence(), value.requestHash(), value.identityHash());
      }
    };
    var accepted = map(map(cases(suite).stream().filter(c -> "task-first-submission-bound".equals(c.get("id"))).findFirst().orElseThrow().get("input")).get("body"));
    assertEquals("STORE_CONTRACT", assertThrows(ProtocolException.class, () -> new DurableOperations(store, JSON).accepted("operation", accepted)).code());
  }

  @Test void codecFailureIsSanitizedAndDurablyRejected() throws Exception {
    var suite = suite(); var binding = binding(suite);
    var row = new OperationStore.Operation("operation", "key", binding, new V1Protocol.Identity("tenant", "subject"),
        (String)suite.get("task_id"), "COMPLETED", "PENDING", null, 1, "a".repeat(64), "b".repeat(64));
    var store = new MemoryStore(row);
    JsonCodec broken = new JsonCodec() {
      public Map<String,Object> readObject(byte[] bytes) { throw new IllegalArgumentException("secret response body"); }
      public String write(Object value) { throw new IllegalArgumentException("secret response body"); }
      public <T> T read(String json, Class<T> type) { throw new IllegalArgumentException("secret response body"); }
    };
    var result = map(map(cases(suite).stream().filter(c -> "result-bound".equals(c.get("id"))).findFirst().orElseThrow().get("input")).get("body"));
    var failure = assertThrows(ProtocolException.class, () -> new DurableOperations(store, broken).complete("operation", result, Map.class));
    assertFalse(failure.toString().contains("secret")); assertNull(failure.getCause());
    assertEquals("RESULT_TYPE_MISMATCH", store.rejection); assertEquals(0, store.writes);
  }

  @Test void cachedResultRequiresCanonicalTaskBinding() throws Exception {
    var suite = suite(); var binding = binding(suite);
    for (String task : new String[] {null, "not-a-task", "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA"}) {
      var row = new OperationStore.Operation("operation", "key", binding, new V1Protocol.Identity("tenant", "subject"),
          task, "COMPLETED", "VALIDATED", "{}", 0, "a".repeat(64), "b".repeat(64));
      assertEquals(DurableOperations.Action.REJECT_STATE, DurableOperations.decide(row));
    }
  }

  @Test void materialBudgetsUnicodeAndIntegralReceiptAreStrict() {
    assertThrows(ProtocolException.class, () -> V1Protocol.materials(Map.of("resume", "x".repeat(64001))));
    assertThrows(ProtocolException.class, () -> V1Protocol.materials(Map.of("resume", "\ud800")));
    assertEquals("🥕", V1Protocol.materials(Map.of("resume", "🥕")).get("resume"));
    assertThrows(ProtocolException.class, () -> V1Protocol.resource(Map.of("name", "resume", "media_type", "text/plain",
        "resource_id", "11111111-1111-4111-8111-111111111111", "revision", 1.0,
        "sha256", V1Protocol.sha256("x"), "characters", 1, "bytes", 1), "resume", "x"));
  }
  private AgentHttp http(HttpServer server, int budget) {
    return new AgentHttp(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), true,
        "synthetic-secret", Duration.ofSeconds(1), budget);
  }
  static final class Subscription implements Flow.Subscription {
    long requested; boolean cancelled;
    public void request(long n) { requested += n; }
    public void cancel() { cancelled = true; }
  }
}
