package org.streamagent.sdk.v1;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** Published TaskDeliveryTools routes; views retain recovery/reconciliation fields. */
public final class TaskDeliveryTools extends PlatformGroup {
  private final int protocol;

  public TaskDeliveryTools(
      AgentHttp http,
      JsonCodec json,
      V1Protocol.Identity identity,
      Duration timeout,
      int protocol) {
    super(http, json, identity, timeout);
    if (protocol != 1 && protocol != 2) throw new ProtocolException("INVALID_REQUEST");
    this.protocol = protocol;
  }

  public CompletableFuture<Map<String, Object>> prepare(
      String task, Map<String, Object> body, String key) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call(
        "POST",
        "/api/v" + protocol + "/tasks/" + PlatformRoutes.uuid(task) + "/delivery-tools",
        body,
        key);
  }

  public CompletableFuture<Map<String, Object>> start(String task, String operation) {
    return call(
        "POST",
        "/api/v"
            + protocol
            + "/tasks/"
            + PlatformRoutes.uuid(task)
            + "/delivery-tools/"
            + PlatformRoutes.uuid(operation)
            + "/start",
        null,
        null);
  }

  public CompletableFuture<Map<String, Object>> receipt(
      String task, String operation, Map<String, Object> body) {
    if (body == null) throw new ProtocolException("INVALID_REQUEST");
    return call(
        "POST",
        "/api/v"
            + protocol
            + "/tasks/"
            + PlatformRoutes.uuid(task)
            + "/delivery-tools/"
            + PlatformRoutes.uuid(operation)
            + "/receipt",
        body,
        null);
  }

  public CompletableFuture<Map<String, Object>> get(String task, String operation) {
    return call(
        "GET",
        "/api/v"
            + protocol
            + "/tasks/"
            + PlatformRoutes.uuid(task)
            + "/delivery-tools/"
            + PlatformRoutes.uuid(operation),
        null,
        null);
  }
}
