package org.streamagent.sdk.v1;

/** Stable, sanitized error codes. Never include response bodies, secrets or codec exception messages. */
public final class ProtocolException extends RuntimeException {
  private final String code;
  public ProtocolException(String code) {
    super("stream-agent protocol: " + code);
    this.code = code;
  }
  public String code() { return code; }
}
