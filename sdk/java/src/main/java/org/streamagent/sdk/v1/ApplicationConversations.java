package org.streamagent.sdk.v1;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Published ApplicationConversations routes; views retain recovery/reconciliation fields. */
public final class ApplicationConversations extends PlatformGroup {
  public ApplicationConversations(
      AgentHttp http, JsonCodec json, V1Protocol.Identity identity, Duration timeout) {
    super(http, json, identity, timeout);
    if (identity.applicationScoped()) throw new ProtocolException("INVALID_IDENTITY");
  }

  public CompletableFuture<Map<String, Object>> create(Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call("POST", "/api/v1/conversations", body, key);
  }

  public CompletableFuture<Map<String, Object>> get(String id) {
    return call("GET", "/api/v1/conversations/" + PlatformRoutes.uuid(id), null, null);
  }

  public CompletableFuture<Map<String, Object>> turn(
      String id, Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    if (!(body.get("text") instanceof String text) || text.isBlank() || text.length() > 4000)
      throw new ProtocolException("INVALID_REQUEST");
    return call("POST", "/api/v1/conversations/" + PlatformRoutes.uuid(id) + "/turns", body, key);
  }

  public CompletableFuture<Map<String, Object>> getTurn(String id, String turn) {
    return call(
        "GET",
        "/api/v1/conversations/" + PlatformRoutes.uuid(id) + "/turns/" + PlatformRoutes.uuid(turn),
        null,
        null);
  }

  public CompletableFuture<Map<String, Object>> cancelTurn(String id, String turn) {
    return call(
        "POST",
        "/api/v1/conversations/"
            + PlatformRoutes.uuid(id)
            + "/turns/"
            + PlatformRoutes.uuid(turn)
            + "/cancel",
        null,
        null);
  }

  public CompletableFuture<Map<String, Object>> close(String id) {
    return call("POST", "/api/v1/conversations/" + PlatformRoutes.uuid(id) + "/close", null, null);
  }

  public CompletableFuture<Map<String, Object>> input(String id, String input) {
    return call(
        "GET",
        "/api/v1/conversations/"
            + PlatformRoutes.uuid(id)
            + "/inputs/"
            + PlatformRoutes.uuid(input),
        null,
        null);
  }

  public CompletableFuture<Map<String, Object>> submitInput(String id, String input, String key) {
    return call(
        "POST",
        "/api/v1/conversations/"
            + PlatformRoutes.uuid(id)
            + "/inputs/"
            + PlatformRoutes.uuid(input)
            + "/submit",
        null,
        key);
  }

  public CompletableFuture<Map<String, Object>> deliveries(String id) {
    return call(
        "GET", "/api/v1/conversations/" + PlatformRoutes.uuid(id) + "/deliveries", null, null);
  }

  public CompletableFuture<Map<String, Object>> ack(String id, String delivery) {
    return call(
        "POST",
        "/api/v1/conversations/"
            + PlatformRoutes.uuid(id)
            + "/deliveries/"
            + PlatformRoutes.uuid(delivery)
            + "/ack",
        null,
        null);
  }

  public CompletableFuture<java.net.http.HttpResponse<Boolean>> events(
      String id, String cursor, SseBody body) {
    PlatformRoutes.uuid(id);
    long sequence = cursor == null ? 0 : V1Protocol.sequence(id, cursor);
    return http.conversationEvents(id, sequence, identity, timeout, body);
  }
}
