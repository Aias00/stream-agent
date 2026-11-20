package org.streamagent.sdk.v1;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Published WorkItems routes; views retain recovery/reconciliation fields. */
public final class WorkItems extends PlatformGroup {
  public WorkItems(AgentHttp http, JsonCodec json, V1Protocol.Identity identity, Duration timeout) {
    super(http, json, identity, timeout);
  }

  public CompletableFuture<Map<String, Object>> create(Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call("POST", "/api/v1/work-items", body, key);
  }

  public CompletableFuture<Map<String, Object>> get(String id) {
    return call("GET", "/api/v1/work-items/" + PlatformRoutes.uuid(id), null, null);
  }

  public CompletableFuture<Map<String, Object>> input(String id, String input) {
    return call(
        "GET",
        "/api/v1/work-items/" + PlatformRoutes.uuid(id) + "/inputs/" + PlatformRoutes.uuid(input),
        null,
        null);
  }

  public CompletableFuture<Map<String, Object>> append(
      String id, Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call("POST", "/api/v1/work-items/" + PlatformRoutes.uuid(id) + "/inputs", body, key);
  }

  public CompletableFuture<Map<String, Object>> execute(
      String id, String input, Map<String, Object> body) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call(
        "POST",
        "/api/v1/work-items/"
            + PlatformRoutes.uuid(id)
            + "/inputs/"
            + PlatformRoutes.uuid(input)
            + "/execute",
        body,
        null);
  }

  public CompletableFuture<Map<String, Object>> recovery(
      String id, Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call("POST", "/api/v1/work-items/" + PlatformRoutes.uuid(id) + "/recovery", body, key);
  }

  public CompletableFuture<Map<String, Object>> retry(
      String id, String input, Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call(
        "POST",
        "/api/v1/work-items/"
            + PlatformRoutes.uuid(id)
            + "/inputs/"
            + PlatformRoutes.uuid(input)
            + "/retry",
        body,
        key);
  }

  public CompletableFuture<Map<String, Object>> transition(
      String id, Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call(
        "POST", "/api/v1/work-items/" + PlatformRoutes.uuid(id) + "/transitions", body, key);
  }

  public CompletableFuture<Map<String, Object>> list(String cursor, int limit) {
    if (limit < 1 || limit > 100) throw new ProtocolException("INVALID_REQUEST");
    return call(
        "GET",
        "/api/v1/work-items?"
            + (cursor == null ? "" : "cursor=" + PlatformRoutes.uuid(cursor) + "&")
            + "limit="
            + limit,
        null,
        null);
  }
}
