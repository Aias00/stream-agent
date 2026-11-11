package org.streamagent.infrastructure.output;

import com.sun.net.httpserver.*;

import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Exercises the real signed SDK HTTP path, not an SDK method mock or a provider conformance claim.
 */
public final class S3WireServer implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    public final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    public final List<String> paths = new CopyOnWriteArrayList<>();
    public final AtomicInteger putStatus = new AtomicInteger(),
            getStatus = new AtomicInteger(),
            puts = new AtomicInteger(),
            gets = new AtomicInteger();
    public final AtomicBoolean signed = new AtomicBoolean(),
            conditional = new AtomicBoolean(),
            checksum = new AtomicBoolean();
    public final Map<String, java.time.Instant> modified = new ConcurrentHashMap<>();
    public final Map<String, byte[]> historical = new ConcurrentHashMap<>();
    public final AtomicInteger deletes = new AtomicInteger(), deleteStatus = new AtomicInteger();
    public final AtomicBoolean deleteConditional = new AtomicBoolean();
    public volatile int pageSize = 1000;
    public volatile int failDeleteAt;
    public volatile boolean versioned, mutateOnDelete;
    public volatile CountDownLatch entered, release;
    public volatile boolean drip;
    public volatile Long claimedLength;

    public S3WireServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(threads);
        server.createContext("/", this::handle);
        server.start();
    }

    public String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String key = exchange.getRequestURI().getPath();
            paths.add(key);
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            signed.set(
                    auth != null
                            && auth.startsWith("AWS4-HMAC-SHA256 ")
                            && auth.contains("/us-east-1/s3/aws4_request"));
            if (exchange.getRequestMethod().equals("GET")
                    && exchange.getRequestURI().getRawQuery() != null
                    && exchange.getRequestURI().getRawQuery().contains("list-type=2")) {
                list(exchange);
                return;
            }
            if (exchange.getRequestMethod().equals("HEAD")) {
                var bytes = objects.get(key);
                if (bytes == null) {
                    error(exchange, 404);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(bytes.length));
                exchange.getResponseHeaders().set("ETag", etag(bytes));
                exchange.getResponseHeaders()
                        .set(
                                "Last-Modified",
                                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(
                                        modified.computeIfAbsent(
                                                        key,
                                                        k ->
                                                                java.time.Instant.now()
                                                                        .truncatedTo(
                                                                                java.time.temporal
                                                                                        .ChronoUnit
                                                                                        .SECONDS))
                                                .atZone(java.time.ZoneOffset.UTC)));
                if (versioned)
                    exchange.getResponseHeaders().set("x-amz-version-id", "source-version");
                exchange.sendResponseHeaders(200, -1);
                return;
            }
            if (exchange.getRequestMethod().equals("DELETE")) {
                int attempt = deletes.incrementAndGet();
                if (attempt == failDeleteAt) {
                    error(exchange, 403);
                    return;
                }
                if (deleteStatus.get() != 0) {
                    error(exchange, deleteStatus.get());
                    return;
                }
                var bytes = objects.get(key);
                if (mutateOnDelete && bytes != null) {
                    bytes = bytes.clone();
                    bytes[0] ^= 1;
                    objects.put(key, bytes);
                }
                String match = exchange.getRequestHeaders().getFirst("If-Match");
                deleteConditional.set(match != null);
                if (bytes == null || !Objects.equals(match, etag(bytes))) {
                    error(exchange, 412);
                    return;
                }
                objects.remove(key);
                if (versioned) {
                    historical.put(key, bytes);
                    exchange.getResponseHeaders().set("x-amz-delete-marker", "true");
                    exchange.getResponseHeaders().set("x-amz-version-id", "fixture-delete-marker");
                }
                exchange.sendResponseHeaders(204, -1);
                return;
            }
            if (exchange.getRequestMethod().equals("PUT")) {
                puts.incrementAndGet();
                byte[] bytes = exchange.getRequestBody().readAllBytes();
                conditional.set("*".equals(exchange.getRequestHeaders().getFirst("If-None-Match")));
                try {
                    checksum.set(
                            Base64.getEncoder()
                                    .encodeToString(
                                            MessageDigest.getInstance("SHA-256").digest(bytes))
                                    .equals(
                                            exchange.getRequestHeaders()
                                                    .getFirst("x-amz-checksum-sha256")));
                } catch (Exception ex) {
                    throw new IOException(ex);
                }
                if (putStatus.get() != 0) {
                    error(exchange, putStatus.get());
                    return;
                }
                if (objects.putIfAbsent(key, bytes) != null) {
                    error(exchange, 412);
                    return;
                }
                modified.putIfAbsent(
                        key,
                        java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
                exchange.getResponseHeaders().set("ETag", etag(bytes));
                exchange.sendResponseHeaders(200, -1);
            } else if (exchange.getRequestMethod().equals("GET")) {
                gets.incrementAndGet();
                var waiting = entered;
                if (waiting != null) {
                    waiting.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                if (getStatus.get() != 0) {
                    error(exchange, getStatus.get());
                    return;
                }
                byte[] bytes = objects.get(key);
                if (bytes == null) {
                    error(exchange, 404);
                    return;
                }
                exchange.sendResponseHeaders(
                        200, claimedLength == null ? bytes.length : claimedLength);
                if (drip) {
                    for (byte value : bytes) {
                        exchange.getResponseBody().write(value);
                        exchange.getResponseBody().flush();
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                } else exchange.getResponseBody().write(bytes);
            } else error(exchange, 403);
        }
    }

    private String etag(byte[] bytes) {
        try {
            return "\""
                    + HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(bytes))
                    + "\"";
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private void list(HttpExchange exchange) throws IOException {
        var query = new HashMap<String, String>();
        for (String pair : exchange.getRequestURI().getRawQuery().split("&")) {
            var parts = pair.split("=", 2);
            query.put(
                    URLDecoder.decode(parts[0], java.nio.charset.StandardCharsets.UTF_8),
                    parts.length == 1
                            ? ""
                            : URLDecoder.decode(parts[1], java.nio.charset.StandardCharsets.UTF_8));
        }
        String bucket = exchange.getRequestURI().getPath() + "/",
                prefix = query.getOrDefault("prefix", "");
        var keys =
                objects.keySet().stream()
                        .filter(key -> key.startsWith(bucket + prefix))
                        .sorted()
                        .toList();
        int offset = Integer.parseInt(query.getOrDefault("continuation-token", "0")),
                end = Math.min(keys.size(), offset + pageSize);
        boolean more = end < keys.size();
        var body =
                new StringBuilder(
                        "<ListBucketResult"
                            + " xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Name>test-audio</Name><IsTruncated>"
                                + more
                                + "</IsTruncated>");
        for (String path : keys.subList(offset, end)) {
            var bytes = objects.get(path);
            var time =
                    modified.computeIfAbsent(
                            path,
                            k ->
                                    java.time.Instant.now()
                                            .truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
            body.append("<Contents><Key>")
                    .append(path.substring(bucket.length()))
                    .append("</Key><LastModified>")
                    .append(time)
                    .append("</LastModified><ETag>")
                    .append(etag(bytes).replace("\"", "&quot;"))
                    .append("</ETag><Size>")
                    .append(bytes.length)
                    .append("</Size><StorageClass>STANDARD</StorageClass></Contents>");
        }
        if (more)
            body.append("<NextContinuationToken>").append(end).append("</NextContinuationToken>");
        body.append("</ListBucketResult>");
        byte[] bytes = body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void error(HttpExchange exchange, int status) throws IOException {
        if (exchange.getRequestMethod().equals("HEAD")) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        byte[] bytes =
                ("<Error><Code>"
                                + (status == 412 ? "PreconditionFailed" : "FixtureFailure")
                                + "</Code><Message>fixture sensitive remote body</Message></Error>")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/xml");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
