package org.streamagent.sdk.v1;

/** Sanitized HTTP failure. No raw problem bodies or credentials are retained. */
public final class PlatformHttpException extends RuntimeException {
  private final int status;
  private final CapacityFeedback feedback;

  public PlatformHttpException(int status, CapacityFeedback feedback) {
    super("stream-agent HTTP: " + status);
    this.status = status;
    this.feedback = feedback;
  }

  public int status() {
    return status;
  }

  public CapacityFeedback feedback() {
    return feedback;
  }
}
