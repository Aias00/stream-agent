package org.streamagent.sdk.v1;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.InvocationTargetException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

final class PlatformConformanceTest {
  private static final TestJson JSON = new TestJson();

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> list(Object value) {
    return (List<Object>) value;
  }

  @TestFactory
  Stream<DynamicTest> sharedCases() throws Exception {
    Path fixture =
        Path.of(System.getProperty("conformance.file")).resolveSibling("v2-platform.json");
    var shared = JSON.readObject(Files.readAllBytes(fixture));
    return list(shared.get("cases")).stream()
        .map(PlatformConformanceTest::map)
        .map(
            c ->
                DynamicTest.dynamicTest(
                    "platform conformance: " + c.get("id"), () -> run(shared, c)));
  }

  private void run(Map<String, Object> shared, Map<String, Object> c) throws Exception {
    var count = new AtomicInteger();
    var serverFailures = new CopyOnWriteArrayList<Throwable>();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          try {
            count.incrementAndGet();
            var expected = map(c.get("request"));
            assertNotNull(expected, "local rejection before transport");
            assertEquals(expected.get("method"), exchange.getRequestMethod());
            assertEquals(expected.get("path"), exchange.getRequestURI().toString());
            var headers = map(expected.get("headers"));
            headers.forEach(
                (name, value) ->
                    assertEquals(value, exchange.getRequestHeaders().getFirst(name), name));
            for (String name : List.of("Idempotency-Key", "Last-Event-ID", "Content-Type"))
              if (!headers.containsKey(name))
                assertNull(exchange.getRequestHeaders().getFirst(name), name);
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            assertEquals(
                expected.get("body"),
                requestBody.length == 0 ? null : JSON.readObject(requestBody));
            var response = map(c.get("response"));
            map(response.get("headers"))
                .forEach((name, value) -> exchange.getResponseHeaders().set(name, (String) value));
            var bytes = new java.io.ByteArrayOutputStream();
            if (response.containsKey("chunks_hex"))
              for (var chunk : list(response.get("chunks_hex")))
                bytes.writeBytes(HexFormat.of().parseHex((String) chunk));
            else
              bytes.writeBytes(
                  (response.containsKey("raw_body")
                          ? (String) response.get("raw_body")
                          : JSON.write(response.get("body")))
                      .getBytes(StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(
                ((Number) response.get("status")).intValue(), bytes.size());
            exchange.getResponseBody().write(bytes.toByteArray());
          } catch (Throwable failure) {
            serverFailures.add(failure);
            exchange.sendResponseHeaders(500, -1);
          } finally {
            exchange.close();
          }
        });
    server.start();
    try (var http =
        new AgentHttp(
            URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
            true,
            (String) shared.get("api_key"),
            Duration.ofSeconds(1),
            1048576)) {
      var i = map(shared.get("identity"));
      var identity = new V1Protocol.Identity((String) i.get("tenant"), (String) i.get("subject"));
      Duration timeout = Duration.ofSeconds(3);
      Object group =
          switch ((String) c.get("group")) {
            case "ContextResources" -> new ContextResources(http, JSON, identity, timeout);
            case "V2Tasks" -> new V2Tasks(http, JSON, identity, timeout);
            case "WorkItems" -> new WorkItems(http, JSON, identity, timeout);
            case "TaskDeliveryTools" ->
                new TaskDeliveryTools(
                    http,
                    JSON,
                    identity,
                    timeout,
                    ((Number) c.getOrDefault("protocol", 2)).intValue());
            case "ApplicationConversations" ->
                new ApplicationConversations(http, JSON, identity, timeout);
            default -> throw new AssertionError("unconsumed group " + c.get("group"));
          };
      Object result = null;
      Throwable failure = null;
      int status = 0;
      var frames = new ArrayList<Map<String, Object>>();
      try {
        var args = new ArrayList<>(list(c.get("args")));
        boolean events = "events".equals(c.get("operation"));
        if (events)
          args.add(
              new SseBody(
                  frame -> {
                    frames.add(
                        Map.of("event", frame.event(), "id", frame.id(), "data", frame.data()));
                    return false;
                  }));
        var method =
            java.util.Arrays.stream(group.getClass().getMethods())
                .filter(
                    m ->
                        m.getName().equals(c.get("operation"))
                            && m.getParameterCount() == args.size())
                .findFirst()
                .orElseThrow();
        var future = (CompletableFuture<?>) method.invoke(group, args.toArray());
        result = future.get(5, TimeUnit.SECONDS);
        if (events) {
          var response = (java.net.http.HttpResponse<?>) result;
          status = response.statusCode();
          if (status != 200)
            failure =
                new PlatformHttpException(status, new CapacityFeedback(false, Duration.ZERO, null));
          result = frames;
        }
      } catch (Throwable error) {
        failure = error;
        while ((failure instanceof InvocationTargetException
                || failure instanceof ExecutionException
                || failure instanceof java.util.concurrent.CompletionException)
            && failure.getCause() != null) failure = failure.getCause();
      }
      assertTrue(serverFailures.isEmpty(), () -> serverFailures.toString());
      assertEquals(c.containsKey("request") ? 1 : 0, count.get(), "request count");
      var expected = map(c.get("expect"));
      if (expected.containsKey("error") || expected.containsKey("local_error")) {
        assertNotNull(failure, "must reject");
        String code;
        if (failure instanceof PlatformHttpException error) {
          code = "HTTP_ERROR";
          status = error.status();
          if (expected.containsKey("reason"))
            assertEquals(expected.get("reason"), error.feedback().reason());
          if (expected.containsKey("retryable"))
            assertEquals(expected.get("retryable"), error.feedback().retryable());
          if (expected.containsKey("retry_after_seconds"))
            assertEquals(
                ((Number) expected.get("retry_after_seconds")).longValue(),
                error.feedback().retryAfter().getSeconds());
        } else if (failure instanceof IllegalArgumentException) {
          // A non-Map body cannot cross Java's typed facade. Reflection enforces that boundary.
          code = "INVALID_REQUEST";
        } else {
          assertInstanceOf(ProtocolException.class, failure);
          code = ((ProtocolException) failure).code();
        }
        assertEquals(expected.getOrDefault("error", expected.get("local_error")), code);
        if (expected.containsKey("status"))
          assertEquals(((Number) expected.get("status")).intValue(), status);
        assertFalse(failure.getMessage().contains((String) shared.get("api_key")));
        assertFalse(failure.getMessage().contains("sensitive"));
      } else {
        assertNull(failure, String.valueOf(failure));
        assertEquals(expected.getOrDefault("frames", expected.get("body")), result);
      }
    } finally {
      server.stop(0);
    }
  }

  @Test
  void legacyPathAndConversationIdentityStayRestricted() {
    try (var http =
        new AgentHttp(
            URI.create("https://synthetic.invalid"), false, "key", Duration.ofSeconds(1), 1024)) {
      var identity = new V1Protocol.Identity("tenant", "subject");
      assertThrows(
          ProtocolException.class,
          () -> http.request("GET", "/api/v2/tasks", null, null, identity, Duration.ofSeconds(1)));
      assertThrows(
          ProtocolException.class,
          () ->
              new ApplicationConversations(
                  http, JSON, V1Protocol.Identity.application(), Duration.ofSeconds(1)));
      assertThrows(
          ProtocolException.class,
          () ->
              http.platformRequest(
                  "POST",
                  "/api/v2/tasks/10000000-0000-4000-8000-000000000001/result",
                  "{}".getBytes(),
                  null,
                  identity,
                  Duration.ofSeconds(1)));
    }
  }
}
