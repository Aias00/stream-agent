package org.streamagent.sdk.v1;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Published ContextResources routes; views retain recovery/reconciliation fields. */
public final class ContextResources extends PlatformGroup {
  public ContextResources(
      AgentHttp http, JsonCodec json, V1Protocol.Identity identity, Duration timeout) {
    super(http, json, identity, timeout);
  }

  public CompletableFuture<Map<String, Object>> upload(Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call("POST", "/api/v1/context-resources", body, key);
  }

  public CompletableFuture<Map<String, Object>> get(String id) {
    return call("GET", "/api/v1/context-resources/" + PlatformRoutes.uuid(id), null, null);
  }

  public CompletableFuture<Map<String, Object>> content(String id) {
    return call(
        "GET", "/api/v1/context-resources/" + PlatformRoutes.uuid(id) + "/content", null, null);
  }

  public CompletableFuture<Map<String, Object>> release(String id) {
    return call(
        "POST", "/api/v1/context-resources/" + PlatformRoutes.uuid(id) + "/release", null, null);
  }

  public CompletableFuture<Map<String, Object>> delete(String id) {
    return call("DELETE", "/api/v1/context-resources/" + PlatformRoutes.uuid(id), null, null);
  }

  public CompletableFuture<Map<String, Object>> forget(String id) {
    return call(
        "DELETE", "/api/v1/context-resources/" + PlatformRoutes.uuid(id) + "/history", null, null);
  }

  public CompletableFuture<Map<String, Object>> usage() {
    return call("GET", "/api/v1/context-resources/usage", null, null);
  }
}
