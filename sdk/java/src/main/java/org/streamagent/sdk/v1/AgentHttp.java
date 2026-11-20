package org.streamagent.sdk.v1;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Bounded JDK transport. Credentials go only to the configured origin; redirects are never
 * followed.
 */
public final class AgentHttp implements AutoCloseable {
  private final URI origin;
  private final String apiKey;
  private final int maxResponseBytes;
  private final HttpClient client;

  public AgentHttp(
      URI origin,
      boolean allowLoopbackHttp,
      String apiKey,
      Duration connectTimeout,
      int maxResponseBytes) {
    this.origin = origin(origin.toString(), allowLoopbackHttp);
    if (apiKey == null
        || apiKey.isBlank()
        || apiKey.length() > 8192
        || apiKey.chars().anyMatch(c -> c < 33 || c > 126))
      throw new ProtocolException("INVALID_CREDENTIAL");
    bounded(connectTimeout, Duration.ofSeconds(30));
    if (maxResponseBytes < 1024 || maxResponseBytes > 1048576)
      throw new ProtocolException("INVALID_BUDGET");
    this.apiKey = apiKey;
    this.maxResponseBytes = maxResponseBytes;
    this.client =
        HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
  }

  public CompletableFuture<HttpResponse<byte[]>> request(
      String method,
      String path,
      byte[] json,
      String idempotencyKey,
      V1Protocol.Identity identity,
      Duration timeout) {
    return request(method, path, json, idempotencyKey, identity, timeout, false);
  }

  public CompletableFuture<HttpResponse<byte[]>> capacity(
      V1Protocol.Identity identity, Duration timeout) {
    return request("GET", "/api/v1/capacity", null, null, identity, timeout);
  }

  /** Explicit conversation family. Task paths retain their original allowlist and protocol. */
  public CompletableFuture<HttpResponse<byte[]>> conversationRequest(
      String method,
      String path,
      byte[] json,
      String idempotencyKey,
      V1Protocol.Identity identity,
      Duration timeout) {
    if (identity == null || identity.applicationScoped())
      throw new ProtocolException("INVALID_IDENTITY");
    return request(method, path, json, idempotencyKey, identity, timeout, true);
  }

  /** Separate allowlist for v3 routing; never accepts a model-supplied target URL. */
  public CompletableFuture<HttpResponse<byte[]>> routingRequest(
      String method,
      String path,
      byte[] json,
      String idempotencyKey,
      V1Protocol.Identity identity,
      Duration timeout) {
    boolean preview = "/api/v3/routes/preview".equals(path),
        dispatch = "/api/v3/routes/dispatch".equals(path);
    boolean read =
        path != null
            && path.matches("/api/v3/routes/decisions/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    if (!(read && "GET".equals(method) && json == null && idempotencyKey == null
        || (preview || dispatch)
            && "POST".equals(method)
            && json != null
            && (preview
                ? idempotencyKey == null
                : idempotencyKey != null && idempotencyKey.matches("[A-Za-z0-9_.:-]{1,128}"))))
      throw new ProtocolException("INVALID_REQUEST");
    return request(method, path, json, idempotencyKey, identity, timeout, false, true);
  }

  private CompletableFuture<HttpResponse<byte[]>> request(
      String method,
      String path,
      byte[] json,
      String idempotencyKey,
      V1Protocol.Identity identity,
      Duration timeout,
      boolean conversation) {
    return request(method, path, json, idempotencyKey, identity, timeout, conversation, false);
  }

  private CompletableFuture<HttpResponse<byte[]>> request(
      String method,
      String path,
      byte[] json,
      String idempotencyKey,
      V1Protocol.Identity identity,
      Duration timeout,
      boolean conversation,
      boolean routing) {
    return request(
        method, path, json, idempotencyKey, identity, timeout, conversation, routing, false);
  }

  public CompletableFuture<HttpResponse<byte[]>> platformRequest(
      String method,
      String path,
      byte[] json,
      String key,
      V1Protocol.Identity identity,
      Duration timeout) {
    PlatformRoutes.require(method, path, json, key);
    if (path.startsWith("/api/v1/conversations")
        && (identity == null || identity.applicationScoped()))
      throw new ProtocolException("INVALID_IDENTITY");
    return request(method, path, json, key, identity, timeout, false, false, true);
  }

  private CompletableFuture<HttpResponse<byte[]>> request(
      String method,
      String path,
      byte[] json,
      String idempotencyKey,
      V1Protocol.Identity identity,
      Duration timeout,
      boolean conversation,
      boolean routing,
      boolean platform) {
    bounded(timeout, Duration.ofMinutes(10));
    if ("/api/v1/capacity".equals(path)
        && (!"GET".equals(method) || json != null || idempotencyKey != null))
      throw new ProtocolException("INVALID_REQUEST");
    if (path != null
        && path.endsWith("/execution")
        && (!method.equals("GET") || json != null || idempotencyKey != null))
      throw new ProtocolException("INVALID_REQUEST");
    if (!(conversation ? Set.of("GET", "POST", "PUT", "DELETE") : Set.of("GET", "POST", "DELETE"))
        .contains(method)) throw new ProtocolException("INVALID_METHOD");
    var request =
        builder(path, identity, timeout, conversation, routing, platform)
            .header("Accept", "application/json");
    if (idempotencyKey != null) {
      if (!platform && !idempotencyKey.matches("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}"))
        throw new ProtocolException("INVALID_IDEMPOTENCY_KEY");
      request.header("Idempotency-Key", idempotencyKey);
    }
    if (json != null) {
      if (json.length > 1048576) throw new ProtocolException("REQUEST_BUDGET");
      request
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofByteArray(json));
    } else request.method(method, HttpRequest.BodyPublishers.noBody());
    var body = new BoundedBody(maxResponseBytes);
    return deadline(client.sendAsync(request.build(), ignored -> body), timeout, body::cancel);
  }

  public CompletableFuture<HttpResponse<Boolean>> events(
      String taskId,
      long committedSequence,
      V1Protocol.Identity identity,
      Duration timeout,
      SseBody body) {
    return events(taskId, committedSequence, identity, timeout, body, false);
  }

  public CompletableFuture<HttpResponse<Boolean>> conversationEvents(
      String conversationId,
      long committedSequence,
      V1Protocol.Identity identity,
      Duration timeout,
      SseBody body) {
    if (identity == null || identity.applicationScoped())
      throw new ProtocolException("INVALID_IDENTITY");
    return events(conversationId, committedSequence, identity, timeout, body, true);
  }

  private CompletableFuture<HttpResponse<Boolean>> events(
      String taskId,
      long committedSequence,
      V1Protocol.Identity identity,
      Duration timeout,
      SseBody body,
      boolean conversation) {
    return eventsPath(
        taskId,
        committedSequence,
        identity,
        timeout,
        body,
        conversation,
        conversation
            ? "/api/v1/conversations/" + taskId + "/events"
            : "/api/v1/tasks/" + taskId + "/events?preview=true",
        false);
  }

  public CompletableFuture<HttpResponse<Boolean>> platformEvents(
      String id,
      String cursor,
      V1Protocol.Identity identity,
      Duration timeout,
      SseBody body,
      boolean preview,
      String consumer) {
    PlatformRoutes.uuid(id);
    long sequence = cursor == null ? 0 : V1Protocol.sequence(id, cursor);
    if (consumer != null && !consumer.matches("[a-z0-9][a-z0-9_-]{0,63}"))
      throw new ProtocolException("INVALID_REQUEST");
    return eventsPath(
        id,
        sequence,
        identity,
        timeout,
        body,
        false,
        "/api/v2/tasks/"
            + id
            + "/events?preview="
            + preview
            + (consumer == null ? "" : "&consumer=" + consumer),
        true);
  }

  private CompletableFuture<HttpResponse<Boolean>> eventsPath(
      String taskId,
      long committedSequence,
      V1Protocol.Identity identity,
      Duration timeout,
      SseBody body,
      boolean conversation,
      String path,
      boolean platform) {
    // Sequence zero means no committed durable frame. Never advance it from received partial bytes.
    if (committedSequence < 0) throw new ProtocolException("INVALID_CURSOR");
    V1Protocol.sequence(taskId, taskId + ":" + Math.max(1, committedSequence));
    bounded(timeout, Duration.ofMinutes(10));
    var request =
        builder(path, identity, timeout, conversation, false, platform)
            .header("Accept", "text/event-stream");
    if (committedSequence > 0) request.header("Last-Event-ID", taskId + ":" + committedSequence);
    var errorBody = new BoundedBody(maxResponseBytes);
    var response =
        client.sendAsync(
            request.GET().build(),
            info -> {
              if (info.statusCode() != 200)
                return HttpResponse.BodySubscribers.mapping(errorBody, ignored -> false);
              String type = info.headers().firstValue("Content-Type").orElse("");
              if (!type.split(";", 2)[0].strip().equalsIgnoreCase("text/event-stream")) {
                throw new ProtocolException("INVALID_CONTENT_TYPE");
              }
              return body;
            });
    return deadline(
        response,
        timeout,
        () -> {
          body.cancel();
          errorBody.cancel();
        });
  }

  private static <T> CompletableFuture<HttpResponse<T>> deadline(
      CompletableFuture<HttpResponse<T>> source, Duration timeout, Runnable cancelBody) {
    var bounded = new CompletableFuture<HttpResponse<T>>();
    source.whenComplete(
        (result, error) -> {
          if (error == null) bounded.complete(result);
          else bounded.completeExceptionally(error);
        });
    bounded.orTimeout(timeout.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
    bounded.whenComplete(
        (result, error) -> {
          if (error != null) {
            cancelBody.run();
            source.cancel(true);
          }
        });
    return bounded;
  }

  private HttpRequest.Builder builder(
      String path, V1Protocol.Identity identity, Duration timeout, boolean conversation) {
    return builder(path, identity, timeout, conversation, false);
  }

  private HttpRequest.Builder builder(
      String path,
      V1Protocol.Identity identity,
      Duration timeout,
      boolean conversation,
      boolean routing) {
    return builder(path, identity, timeout, conversation, routing, false);
  }

  private HttpRequest.Builder builder(
      String path,
      V1Protocol.Identity identity,
      Duration timeout,
      boolean conversation,
      boolean routing,
      boolean platform) {
    String uuid = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";
    if (platform) {
      // The public platform entry points validated method, path, body and key together.
    } else if (routing) {
      if (path == null
          || !(path.equals("/api/v3/routes/preview")
              || path.equals("/api/v3/routes/dispatch")
              || path.matches("/api/v3/routes/decisions/" + uuid)))
        throw new ProtocolException("INVALID_PATH");
    } else if (conversation) {
      if (identity == null
          || identity.applicationScoped()
          || path == null
          || !(path.equals("/api/v1/conversations")
              || path.matches(
                  "/api/v1/conversations/"
                      + uuid
                      + "(?:/(?:turns|close|events|operations|reminders|user-memory|deliveries)|/(?:turns|inputs|operations|reminders)/"
                      + uuid
                      + "(?:/cancel)?|/inputs/"
                      + uuid
                      + "/submit|/deliveries/"
                      + uuid
                      + "/ack|/user-memory/[A-Za-z0-9][A-Za-z0-9_.-]{0,79}(?:\\?expected_version=(?:0|[1-9][0-9]{0,15}))?)?")))
        throw new ProtocolException("INVALID_PATH");
    } else if (path == null
        || !(path.equals("/api/v1/tasks")
            || path.equals("/api/v1/context-resources")
            || path.equals("/api/v1/capacity")
            || path.equals("/api/v1/capabilities")
            || path.matches(
                "/api/v1/tasks/"
                    + uuid
                    + "(?:/(?:result|cancel|execution)|/events\\?preview=true)?"))) {
      throw new ProtocolException("INVALID_PATH");
    }
    if (identity == null) throw new ProtocolException("INVALID_IDENTITY");
    URI destination;
    try {
      destination = origin.resolve(path);
    } catch (IllegalArgumentException e) {
      throw new ProtocolException("INVALID_PATH");
    }
    if (!origin.getRawAuthority().equals(destination.getRawAuthority())
        || !origin.getScheme().equals(destination.getScheme()))
      throw new ProtocolException("INVALID_ORIGIN");
    var builder = HttpRequest.newBuilder(destination).timeout(timeout).header("X-API-Key", apiKey);
    if (!identity.applicationScoped()) {
      builder
          .header("X-Agent-Tenant", identity.tenant())
          .header("X-Agent-Subject", identity.subject());
    }
    return builder;
  }

  public static URI origin(String value, boolean allowLoopbackHttp) {
    try {
      URI uri = URI.create(value);
      String host = uri.getHost();
      boolean loopback =
          host != null && Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(host);
      if (!("https".equals(uri.getScheme())
              || ("http".equals(uri.getScheme()) && loopback && allowLoopbackHttp))
          || host == null
          || uri.getUserInfo() != null
          || uri.getQuery() != null
          || uri.getFragment() != null
          || !(uri.getPath().isEmpty() || "/".equals(uri.getPath())))
        throw new ProtocolException("INVALID_ORIGIN");
      return URI.create(uri.getScheme() + "://" + uri.getRawAuthority());
    } catch (IllegalArgumentException | NullPointerException e) {
      throw new ProtocolException("INVALID_ORIGIN");
    }
  }

  private static void bounded(Duration value, Duration max) {
    if (value == null || value.isNegative() || value.isZero() || value.compareTo(max) > 0) {
      throw new ProtocolException("INVALID_TIMEOUT");
    }
  }

  @Override
  public void close() {
    client.shutdownNow();
  }
}
