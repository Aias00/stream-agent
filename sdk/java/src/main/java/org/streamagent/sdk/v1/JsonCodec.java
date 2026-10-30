package org.streamagent.sdk.v1;

import java.util.Map;

/** Host-owned JSON implementation: reject duplicate keys/trailing tokens and preserve integral numbers. */
public interface JsonCodec {
  Map<String, Object> readObject(byte[] utf8);
  /** Stable canonical object encoding; preserve an application's existing durable fingerprint format. */
  String write(Object value);
  <T> T read(String json, Class<T> type);
}
