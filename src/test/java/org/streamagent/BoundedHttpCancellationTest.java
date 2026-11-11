package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.http.BoundedHttp;

import java.net.URI;
import java.net.http.*;
import java.util.concurrent.*;

class BoundedHttpCancellationTest {
    @Test
    void interruptedInvokerCancelsTheOutstandingHttpExchange() throws Exception {
        var client = mock(HttpClient.class);
        var sent = new CountDownLatch(1);
        var exchange = new CompletableFuture<HttpResponse<byte[]>>();
        when(client.sendAsync(
                        any(HttpRequest.class),
                        org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<byte[]>>any()))
                .thenAnswer(
                        call -> {
                            sent.countDown();
                            return exchange;
                        });
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1/fixture")).build();
        var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
        var preserved = new java.util.concurrent.atomic.AtomicBoolean();
        var thread =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    try {
                                        BoundedHttp.send(client, request, 30000, 1024);
                                    } catch (Throwable ex) {
                                        failure.set(ex);
                                        preserved.set(Thread.currentThread().isInterrupted());
                                    }
                                });
        assertTrue(sent.await(3, TimeUnit.SECONDS));
        thread.interrupt();
        thread.join(3000);
        assertFalse(thread.isAlive());
        assertInstanceOf(InterruptedException.class, failure.get());
        assertTrue(preserved.get());
        assertTrue(exchange.isCancelled());
    }
}
