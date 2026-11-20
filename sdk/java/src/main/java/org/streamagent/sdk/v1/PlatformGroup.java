package org.streamagent.sdk.v1;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/** Shared transport; runtime JSON remains host-owned as in the v1 durable SDK. */
abstract class PlatformGroup {
  protected final AgentHttp http;
  protected final JsonCodec json;
  protected final V1Protocol.Identity identity;
  protected final Duration timeout;

  PlatformGroup(AgentHttp http, JsonCodec json, V1Protocol.Identity identity, Duration timeout) {
    this.http = Objects.requireNonNull(http);
    this.json = Objects.requireNonNull(json);
    this.identity = Objects.requireNonNull(identity);
    this.timeout = Objects.requireNonNull(timeout);
  }

  protected CompletableFuture<Map<String, Object>> call(
      String method, String path, Map<String, Object> body, String key) {
    byte[] bytes = body == null ? null : json.write(body).getBytes(StandardCharsets.UTF_8);
    return http.platformRequest(method, path, bytes, key, identity, timeout)
        .thenApply(
            response -> {
              if (response.statusCode() < 200 || response.statusCode() >= 300)
                throw new PlatformHttpException(
                    response.statusCode(), CapacityFeedback.read(response, json));
              if (!response
                  .headers()
                  .firstValue("Content-Type")
                  .orElse("")
                  .split(";", 2)[0]
                  .strip()
                  .equalsIgnoreCase("application/json"))
                throw new ProtocolException("INVALID_JSON");
              var value = json.readObject(response.body());
              if (value == null) throw new ProtocolException("INVALID_RESPONSE");
              return value;
            });
  }
}
