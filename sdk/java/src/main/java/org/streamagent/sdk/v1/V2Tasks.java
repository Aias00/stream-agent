package org.streamagent.sdk.v1;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Published V2Tasks routes; views retain recovery/reconciliation fields. */
public final class V2Tasks extends PlatformGroup {
  public V2Tasks(AgentHttp http, JsonCodec json, V1Protocol.Identity identity, Duration timeout) {
    super(http, json, identity, timeout);
  }

  public CompletableFuture<Map<String, Object>> capabilities() {
    return call("GET", "/api/v2/capabilities", null, null);
  }

  public CompletableFuture<Map<String, Object>> capability(String id, String version) {
    return call(
        "GET",
        "/api/v2/capabilities/"
            + PlatformRoutes.identifier(id, 100)
            + "?version="
            + PlatformRoutes.identifier(version, 32),
        null,
        null);
  }

  public CompletableFuture<Map<String, Object>> submit(Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call("POST", "/api/v2/tasks", body, key);
  }

  public CompletableFuture<Map<String, Object>> get(String id) {
    return call("GET", "/api/v2/tasks/" + PlatformRoutes.uuid(id), null, null);
  }

  public CompletableFuture<Map<String, Object>> execution(String id) {
    return call("GET", "/api/v2/tasks/" + PlatformRoutes.uuid(id) + "/execution", null, null);
  }

  public CompletableFuture<Map<String, Object>> usage(String id) {
    return call("GET", "/api/v2/tasks/" + PlatformRoutes.uuid(id) + "/usage", null, null);
  }

  public CompletableFuture<Map<String, Object>> result(String id) {
    return call("GET", "/api/v2/tasks/" + PlatformRoutes.uuid(id) + "/result", null, null);
  }

  public CompletableFuture<Map<String, Object>> cancel(
      String id, Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call("POST", "/api/v2/tasks/" + PlatformRoutes.uuid(id) + "/cancel", body, key);
  }

  public CompletableFuture<java.net.http.HttpResponse<Boolean>> events(
      String id, String cursor, boolean preview, String consumer, SseBody body) {
    return http.platformEvents(id, cursor, identity, timeout, body, preview, consumer);
  }
}
