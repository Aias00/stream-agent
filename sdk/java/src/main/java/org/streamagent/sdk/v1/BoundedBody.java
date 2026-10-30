package org.streamagent.sdk.v1;

import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/** Cancels before allocating beyond the response byte budget. */
public final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
  private final CompletableFuture<byte[]> result = new CompletableFuture<>();
  private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
  private final int limit;
  private Flow.Subscription subscription;
  public BoundedBody(int limit) {
    if (limit < 1 || limit > 16 * 1024 * 1024) throw new ProtocolException("INVALID_BUDGET");
    this.limit = limit;
  }
  @Override public CompletionStage<byte[]> getBody() { return result; }
  @Override public void onSubscribe(Flow.Subscription value) {
    if (subscription != null || result.isDone()) { value.cancel(); return; }
    subscription = value; value.request(1);
  }
  @Override public void onNext(List<ByteBuffer> buffers) {
    if (result.isDone()) return;
    for (ByteBuffer buffer : buffers) {
      if (buffer.remaining() > limit - bytes.size()) {
        subscription.cancel(); result.completeExceptionally(new ProtocolException("READ_BUDGET")); return;
      }
      byte[] chunk = new byte[buffer.remaining()]; buffer.get(chunk); bytes.writeBytes(chunk);
    }
    subscription.request(1);
  }
  public void cancel() {
    if (subscription != null) subscription.cancel();
    result.cancel(false);
  }
  @Override public void onError(Throwable error) { result.completeExceptionally(new ProtocolException("TRANSPORT_FAILURE")); }
  @Override public void onComplete() { result.complete(bytes.toByteArray()); }
}
