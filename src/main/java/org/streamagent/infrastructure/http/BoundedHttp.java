package org.streamagent.infrastructure.http;

import java.io.ByteArrayOutputStream;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.Flow;

/** Byte budget and whole-response deadline, including servers that never close a response body. */
public final class BoundedHttp {
    private BoundedHttp() {}

    public static HttpResponse<byte[]> send(
            HttpClient client, HttpRequest request, long timeoutMs, int limit) throws Exception {
        var future = client.sendAsync(request, info -> new Body(limit));
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException ex) {
            future.cancel(true);
            throw new java.net.http.HttpTimeoutException("remote response deadline");
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw ex;
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof java.io.IOException io) throw io;
            throw new IllegalStateException("remote response unavailable", ex.getCause());
        }
    }

    private static final class Body implements HttpResponse.BodySubscriber<byte[]> {
        final int limit;
        final CompletableFuture<byte[]> result = new CompletableFuture<>();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Flow.Subscription subscription;

        Body(int limit) {
            this.limit = limit;
        }

        public CompletionStage<byte[]> getBody() {
            return result;
        }

        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        public void onNext(List<ByteBuffer> chunks) {
            for (var chunk : chunks) {
                if ((long) bytes.size() + chunk.remaining() > limit) {
                    subscription.cancel();
                    result.completeExceptionally(
                            new IllegalStateException("remote response byte budget"));
                    return;
                }
                var value = new byte[chunk.remaining()];
                chunk.get(value);
                bytes.writeBytes(value);
            }
            subscription.request(1);
        }

        public void onError(Throwable error) {
            result.completeExceptionally(error);
        }

        public void onComplete() {
            result.complete(bytes.toByteArray());
        }
    }
}
