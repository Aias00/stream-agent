package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

class WorkerDrainTest {
    @Test
    void drainsRealHttpModelStreamBeforeDisposingNetworkResources() throws Exception {
        var requested = new CountDownLatch(1);
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.setExecutor(executor);
        upstream.createContext(
                "/v1/chat/completions",
                exchange -> {
                    try {
                        exchange.getRequestBody().readAllBytes();
                        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                        exchange.sendResponseHeaders(200, 0);
                        requested.countDown();
                        for (int i = 1; i <= 4; i++) {
                            exchange.getResponseBody()
                                    .write(
                                            ("data: {\"choices\":[{\"delta\":{\"content\":\""
                                                            + i
                                                            + "\"}}]}\n\n")
                                                    .getBytes(StandardCharsets.UTF_8));
                            exchange.getResponseBody().flush();
                            Thread.sleep(250);
                        }
                        exchange.getResponseBody()
                                .write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                    } catch (Exception ignored) {
                    } finally {
                        exchange.close();
                    }
                });
        upstream.start();
        try (var cluster = new DistributedDeploymentTest.Cluster("h2")) {
            cluster.start(
                    "draining-worker",
                    "worker",
                    0,
                    0,
                    "",
                    "--agent.models.mode=compatible",
                    "--agent.models.chat-model=fixture",
                    "--agent.models.base-url=http://127.0.0.1:"
                            + upstream.getAddress().getPort()
                            + "/v1");
            var binding = DurableStoreTest.bind(cluster.store);
            String run =
                    cluster.store
                            .accept(binding, DurableStoreTest.command(1, "stream during shutdown"))
                            .runId();
            assertTrue(requested.await(10, TimeUnit.SECONDS));
            cluster.stopGracefully("draining-worker");
            assertEquals("COMPLETED", cluster.store.run(run).status());
            assertEquals("1234", cluster.store.run(run).output());
        } finally {
            upstream.stop(0);
            executor.shutdownNow();
        }
    }
}
