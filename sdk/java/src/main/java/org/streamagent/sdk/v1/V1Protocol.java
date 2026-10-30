package org.streamagent.sdk.v1;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/** Strict v1 receipts; preview text is never a validated structured result. */
public final class V1Protocol {
  private V1Protocol() {}
  public enum TaskStatus { QUEUED, RUNNING, COMPLETED, FAILED, CANCELLED, EXPIRED }
  public record Binding(String capabilityId, String version, String schemaHash) {
    public Binding {
      if (capabilityId == null || !capabilityId.matches("[A-Za-z0-9_.-]{1,100}")
          || version == null || !version.matches("[A-Za-z0-9_.-]{1,32}")
          || schemaHash == null || !schemaHash.matches("[a-f0-9]{64}")) fail("INVALID_BINDING");
    }
  }
  public static final class Identity {
    private final String tenant;
    private final String subject;
    public Identity(String tenant, String subject) {
      requireIdentity(tenant); requireIdentity(subject);
      this.tenant = tenant; this.subject = subject;
    }
    private Identity() { tenant = null; subject = null; }
    /** Explicit application-only legacy scope; never use it as a fallback for invalid user identity. */
    public static Identity application() { return new Identity(); }
    public String tenant() { return tenant; }
    public String subject() { return subject; }
    public boolean applicationScoped() { return tenant == null; }
    @Override public boolean equals(Object other) {
      return other instanceof Identity value && java.util.Objects.equals(tenant, value.tenant)
          && java.util.Objects.equals(subject, value.subject);
    }
    @Override public int hashCode() { return java.util.Objects.hash(tenant, subject); }
  }
  public record TaskReceipt(String taskId, Binding binding, TaskStatus status) {}
  public record ResultReceipt(String taskId, Binding binding, Map<String, Object> data) {}
  public record ResourceReceipt(String resourceId, int revision, String sha256,
      long characters, long bytes) {}

  public static TaskReceipt task(Map<String, Object> value, String expectedTaskId, Binding binding) {
    String id = text(value, "id");
    if (!uuid(id) || (expectedTaskId != null && !expectedTaskId.equals(id))
        || !binding.capabilityId().equals(text(value, "capability_id"))
        || !binding.version().equals(text(value, "capability_version"))) fail("CONTRACT_MISMATCH");
    if (value.containsKey("result_status") && !Set.of("PENDING", "VALIDATED", "INVALID")
        .contains(text(value, "result_status"))) fail("CONTRACT_MISMATCH");
    try { return new TaskReceipt(id, binding, TaskStatus.valueOf(text(value, "status"))); }
    catch (IllegalArgumentException e) { throw new ProtocolException("CONTRACT_MISMATCH"); }
  }

  public static ResultReceipt result(Map<String, Object> value, String taskId, Binding binding) {
    if (!uuid(taskId) || !taskId.equals(text(value, "task_id"))
        || !binding.version().equals(text(value, "capability_version"))
        || !"VALIDATED".equals(text(value, "validation"))
        || !binding.schemaHash().equals(text(value, "schema_hash"))) fail("CONTRACT_MISMATCH");
    Object data = value == null ? null : value.get("data");
    if (!(data instanceof Map<?, ?> map) || map.keySet().stream().anyMatch(k -> !(k instanceof String))) {
      throw new ProtocolException("CONTRACT_MISMATCH");
    }
    @SuppressWarnings("unchecked") Map<String, Object> object = (Map<String, Object>) data;
    return new ResultReceipt(taskId, binding, java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(object)));
  }

  public static ResourceReceipt resource(Map<String, Object> value, String name, String content) {
    if (value == null || name == null || content == null || !validUnicode(content)) fail("RESOURCE_MISMATCH");
    long characters = content.codePointCount(0, content.length());
    long bytes = content.getBytes(StandardCharsets.UTF_8).length;
    String id = text(value, "resource_id");
    if (!name.equals(text(value, "name")) || !"text/plain".equals(text(value, "media_type"))
        || (value.containsKey("deleted") && !Boolean.FALSE.equals(value.get("deleted"))) || !uuid(id)
        || integral(value.get("revision")) != 1 || !sha256(content).equals(text(value, "sha256"))
        || integral(value.get("characters")) != characters || integral(value.get("bytes")) != bytes) {
      fail("RESOURCE_MISMATCH");
    }
    return new ResourceReceipt(id, 1, sha256(content), characters, bytes);
  }

  public static Map<String, String> materials(Map<String, String> values) {
    if (values == null || values.size() > 4) fail("INVALID_MATERIALS");
    var ordered = new TreeMap<String, String>();
    long characters = 0;
    long bytes = 0;
    for (var entry : values.entrySet()) {
      String name = entry.getKey(); String content = entry.getValue();
      if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || content == null
          || content.isBlank() || !validUnicode(content)) fail("INVALID_MATERIALS");
      characters += content.codePointCount(0, content.length());
      bytes += content.getBytes(StandardCharsets.UTF_8).length;
      if (characters > 64000 || bytes > 262144) fail("MATERIAL_BUDGET");
      ordered.put(name, content);
    }
    return java.util.Collections.unmodifiableMap(ordered);
  }

  public static void shortInput(String json) {
    if (json == null || !validUnicode(json) || json.length() > 4000
        || json.getBytes(StandardCharsets.UTF_8).length > 16000) fail("INPUT_BUDGET");
  }

  public static long sequence(String taskId, String id) {
    String prefix = taskId + ":";
    if (!uuid(taskId) || id == null || !id.startsWith(prefix)
        || !id.substring(prefix.length()).matches("[1-9][0-9]{0,18}")) fail("INVALID_CURSOR");
    try { return Long.parseLong(id.substring(prefix.length())); }
    catch (NumberFormatException e) { throw new ProtocolException("INVALID_CURSOR"); }
  }

  public static boolean terminal(String status) {
    return Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED").contains(status);
  }
  public static boolean failure(String status) { return Set.of("FAILED", "CANCELLED", "EXPIRED").contains(status); }
  public static String text(Map<String, Object> value, String key) {
    return value != null && value.get(key) instanceof String text ? text : "";
  }
  public static void requireIdentity(String value) {
    if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}")) fail("INVALID_IDENTITY");
  }
  public static String sha256(String text) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
    catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
  }
  private static long integral(Object value) {
    if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
    if (value instanceof BigInteger number && number.bitLength() < 64) return number.longValue();
    return Long.MIN_VALUE;
  }
  public static boolean validTaskId(String value) { return uuid(value); }
  private static boolean uuid(String value) {
    try { return UUID.fromString(value).toString().equals(value); }
    catch (IllegalArgumentException | NullPointerException e) { return false; }
  }
  private static boolean validUnicode(String value) {
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (Character.isHighSurrogate(c)) {
        if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) return false;
      } else if (Character.isLowSurrogate(c)) return false;
    }
    return true;
  }
  private static void fail(String code) { throw new ProtocolException(code); }
}
