package com.dwinovo.numen.api.agent.http;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpLlmTransportTest {

    private HttpServer server;
    private ExecutorService serverThreads;
    private String base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverThreads = Executors.newCachedThreadPool();
        server.setExecutor(serverThreads);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
        serverThreads.shutdownNow();
    }

    private static Throwable unwrap(Throwable err) {
        return err instanceof CompletionException && err.getCause() != null ? err.getCause() : err;
    }

    @Test
    void postFailsWhen2xxResponseExceedsCap() throws Exception {
        server.createContext("/big", exchange -> {
            byte[] body = ("{\"data\":\"" + "a".repeat(200) + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of(), null, 64, 64, 128);

        Throwable err = transport.post(base + "/big", "k", new JsonObject())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);

        IOException io = assertInstanceOf(IOException.class, unwrap(err));
        assertTrue(io.getMessage().contains("64 bytes"), io.getMessage());
    }

    @Test
    void postTruncatesOversizedNon2xxErrorBody() throws Exception {
        server.createContext("/err", exchange -> {
            byte[] body = "e".repeat(200).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of(), null, 1024, 64, 128);

        Throwable err = transport.post(base + "/err", "k", new JsonObject())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);

        LlmHttpException http = assertInstanceOf(LlmHttpException.class, unwrap(err));
        assertEquals(500, http.statusCode());
        assertTrue(http.responseBody().endsWith("...[truncated]"), http.responseBody());
        assertTrue(http.responseBody().length() < 100, String.valueOf(http.responseBody().length()));
    }

    @Test
    void postTruncatesNonJson2xxBodyInExceptionMessage() throws Exception {
        server.createContext("/html", exchange -> {
            byte[] body = ("<html>" + "x".repeat(2000) + "</html>").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of());

        Throwable err = transport.post(base + "/html", "k", new JsonObject())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);

        LlmHttpException http = assertInstanceOf(LlmHttpException.class, unwrap(err));
        assertEquals(200, http.statusCode());
        assertTrue(http.responseBody().length() < 800, String.valueOf(http.responseBody().length()));
    }

    @Test
    void postAndPostSseReturnFailedFutureOnInvalidUrl() throws Exception {
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of());

        Throwable postErr = transport.post("not a valid url", "k", new JsonObject())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);
        Throwable sseErr = transport.postSse("not a valid url", "k", new JsonObject(), c -> { }, new CancelToken())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);

        assertInstanceOf(IllegalArgumentException.class, unwrap(postErr));
        assertInstanceOf(IllegalArgumentException.class, unwrap(sseErr));
    }

    @Test
    void sseFailsImmediatelyWithoutRetryingWhenEventExceedsCap() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/sse", exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data: {\"v\":\"" + "a".repeat(200) + "\"}\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            } finally {
                exchange.close();
            }
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of(), null, 1024, 64, 64);

        Throwable err = transport.postSse(base + "/sse", "k", new JsonObject(), c -> { }, new CancelToken())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);

        IOException io = assertInstanceOf(IOException.class, unwrap(err));
        assertTrue(io.getMessage().contains("64 chars"), io.getMessage());
        assertEquals(1, requests.get());
    }

    @Test
    void unterminatedDataFailsWithoutWaitingForEofOrRetrying() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        server.createContext("/unterminated", exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(("data:" + "a".repeat(65)).getBytes(StandardCharsets.UTF_8));
                out.flush();
                release.await(15, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of(), null, 1024, 64, 64);
        try {
            Throwable err = transport.postSse(base + "/unterminated", "k", new JsonObject(),
                            c -> { }, new CancelToken())
                    .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);
            IOException io = assertInstanceOf(IOException.class, unwrap(err));
            assertTrue(io.getMessage().contains("64 chars"), io.getMessage());
            assertEquals(1, requests.get());
        } finally {
            release.countDown();
        }
    }

    private static final class StreamProbe implements Flow.Subscription {
        final CancelToken cancel = new CancelToken();
        final AtomicReference<Throwable> fatal = new AtomicReference<>();
        final List<String> seen = new CopyOnWriteArrayList<>();
        final HttpLlmTransport.SseSubscriber subscriber;
        boolean cancelled;

        StreamProbe(int limit) {
            subscriber = new HttpLlmTransport.SseSubscriber("test", c -> seen.add(c.get("v").getAsString()),
                    new AtomicLong(), new AtomicLong(), cancel, limit, fatal::set);
            subscriber.onSubscribe(this);
        }

        void send(String text) {
            subscriber.onNext(List.of(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8))));
        }

        @Override public void request(long n) { }
        @Override public void cancel() { cancelled = true; }
    }

    @Test
    void splitUtf8CrLfAndMultilineAtExactLimitThenFinalEventAtEof() {
        String payload = "{\"v\":\n\"你好🌱\"}";
        StreamProbe stream = new StreamProbe(payload.length());
        String events = "\uFEFF: ping\r\nevent: x\r\ndata: {\"v\":\r\ndata:\"你好🌱\"}\r\n\r\n"
                + "data:[DONE]\r\rdata:{\"v\":2}";
        for (byte b : events.getBytes(StandardCharsets.UTF_8)) {
            stream.subscriber.onNext(List.of(ByteBuffer.wrap(new byte[] { b })));
        }
        assertEquals(List.of("你好🌱"), stream.seen);
        stream.subscriber.onComplete();
        assertEquals("", stream.subscriber.getBody().join());
        assertEquals(List.of("你好🌱", "2"), stream.seen);
        assertNull(stream.fatal.get());
    }

    @Test
    void dataSpansMultipleDecoderWindowsIncludingSplitSupplementaryCharacter() {
        String head = "data: {\"v\":\"";
        String value = "a".repeat(4095 - head.length()) + "🌱" + "田".repeat(4096);
        String payload = "{\"v\":\"" + value + "\"}";
        StreamProbe stream = new StreamProbe(payload.length());
        stream.send("data: " + payload + "\n\n");
        assertEquals(List.of(value), stream.seen);
        assertNull(stream.fatal.get());
    }

    @Test
    void multilineOverflowCountsSeparatorAndStopsBeforeNextEvent() {
        StreamProbe stream = new StreamProbe(8);
        stream.send("data: abc\ndata: 1234");
        assertNull(stream.fatal.get());
        stream.send("5\n\ndata: {\"v\":1}\n\n");
        assertInstanceOf(IOException.class, stream.fatal.get());
        assertTrue(stream.cancelled);
        assertTrue(stream.subscriber.getBody().isCompletedExceptionally());
        assertTrue(stream.seen.isEmpty());
    }

    @Test
    void unterminatedCommentIsAlsoBounded() {
        StreamProbe stream = new StreamProbe(64);
        stream.send(":" + "x".repeat(100));
        assertInstanceOf(IOException.class, stream.fatal.get());
        assertTrue(stream.cancelled);
        assertTrue(stream.seen.isEmpty());
    }

    @Test
    void cancellingDuringPartialEventDropsRemainderAndFinalFlush() {
        StreamProbe stream = new StreamProbe(64);
        stream.send("data: {\"v\":1}\n");
        stream.cancel.cancel();
        stream.send("\ndata: {\"v\":2}\n\n");
        stream.subscriber.onComplete();
        assertTrue(stream.cancelled);
        assertTrue(stream.subscriber.getBody().isCancelled());
        assertNull(stream.fatal.get());
        assertTrue(stream.seen.isEmpty());
    }

    @Test
    void sseHandlerExceptionDoesNotAbortSubsequentChunks() throws Exception {
        server.createContext("/sse", exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write("data: {\"n\":1}\n\n".getBytes(StandardCharsets.UTF_8));
                out.write("data: {\"n\":2}\n\n".getBytes(StandardCharsets.UTF_8));
                out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
                out.flush();
            } finally {
                exchange.close();
            }
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of());
        List<Integer> seen = new CopyOnWriteArrayList<>();

        CompletableFuture<Void> done = transport.postSse(base + "/sse", "k", new JsonObject(), chunk -> {
            int n = chunk.get("n").getAsInt();
            seen.add(n);
            if (n == 1) {
                throw new RuntimeException("boom in handler");
            }
        }, new CancelToken());

        done.get(5, TimeUnit.SECONDS);
        assertEquals(List.of(1, 2), seen);
    }

    @Test
    void rejectedRequestWithNullModelAndLargeToolsStillReturnsHttpException() throws Exception {
        server.createContext("/sse", exchange -> {
            byte[] body = "{\"error\":\"bad request\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(400, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        JsonObject req = new JsonObject();
        req.add("model", JsonNull.INSTANCE);
        JsonArray tools = new JsonArray();
        JsonObject tool = new JsonObject();
        tool.addProperty("description", "d".repeat(5000));
        tools.add(tool);
        req.add("tools", tools);
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of());

        Throwable err = transport.postSse(base + "/sse", "k", req, c -> { }, new CancelToken())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);

        LlmHttpException http = assertInstanceOf(LlmHttpException.class, unwrap(err));
        assertEquals(400, http.statusCode());
    }

    @Test
    void redactionHelpersStripCredentialsAndTokens() {
        assertEquals("https://***@api.example.com:8443/v1/chat",
                HttpLlmTransport.redactUrl("https://alice:p@ss@api.example.com:8443/v1/chat?api_key=secret#frag"));
        assertEquals("http://***@proxy.local:8080",
                HttpLlmTransport.redactProxy("http://alice:secret@proxy.local:8080"));
        assertEquals("***@proxy.local:8080",
                HttpLlmTransport.redactProxy("alice:secret@proxy.local:8080"));
        assertNull(HttpLlmTransport.proxySelector("http://alice:secret@proxy.local:8080"));
        assertNull(HttpLlmTransport.proxySelector("http://proxy.local:99999"));

        String redacted = HttpLlmTransport.redactSecrets(
                "bad key my-custom-secret, Authorization: Bearer abc.def.ghi, sk-1234567890abcdef",
                "my-custom-secret");
        assertFalse(redacted.contains("my-custom-secret"), redacted);
        assertFalse(redacted.contains("abc.def.ghi"), redacted);
        assertFalse(redacted.contains("sk-1234567890abcdef"), redacted);
        assertTrue(redacted.contains("Bearer ***"), redacted);
        assertTrue(redacted.contains("sk-***"), redacted);
    }

    @Test
    void postRedactsSecretsInNonJson2xxBody() throws Exception {
        String apiKey = "my-nonjson-secret-key";
        server.createContext("/html-secret", exchange -> {
            byte[] body = ("<html>bad key " + apiKey
                    + " Bearer abc.def.ghi sk-1234567890abcdef</html>").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of());

        Throwable err = transport.post(base + "/html-secret", apiKey, new JsonObject())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);

        LlmHttpException http = assertInstanceOf(LlmHttpException.class, unwrap(err));
        assertEquals(200, http.statusCode());
        assertFalse(http.responseBody().contains(apiKey), http.responseBody());
        assertFalse(http.responseBody().contains("abc.def.ghi"), http.responseBody());
        assertFalse(http.responseBody().contains("sk-1234567890abcdef"), http.responseBody());
        assertTrue(http.responseBody().contains("Bearer ***"), http.responseBody());
        assertTrue(http.responseBody().contains("sk-***"), http.responseBody());
    }

    @Test
    void postRedactsSecretsInNonJsonObjectExceptionMessage() throws Exception {
        String apiKey = "my-array-secret-key";
        server.createContext("/json-array-secret", exchange -> {
            byte[] body = ("[\"" + apiKey + "\",\"Bearer abc.def.ghi\",\"sk-1234567890abcdef\"]")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of());

        Throwable err = transport.post(base + "/json-array-secret", apiKey, new JsonObject())
                .handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);

        LlmHttpException http = assertInstanceOf(LlmHttpException.class, unwrap(err));
        assertEquals(200, http.statusCode());
        assertFalse(http.responseBody().contains(apiKey), http.responseBody());
        assertFalse(http.responseBody().contains("abc.def.ghi"), http.responseBody());
        assertFalse(http.responseBody().contains("sk-1234567890abcdef"), http.responseBody());
        assertTrue(http.responseBody().contains("Bearer ***"), http.responseBody());
        assertTrue(http.responseBody().contains("sk-***"), http.responseBody());
    }

    @Test
    void postSseRetryAfterBackoffCanBeCancelled() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch firstResponded = new CountDownLatch(1);
        server.createContext("/retry-after", exchange -> {
            requests.incrementAndGet();
            byte[] body = "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Retry-After", "30");
            exchange.sendResponseHeaders(429, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
            firstResponded.countDown();
        });
        HttpLlmTransport transport = new HttpLlmTransport(null, Map.of());
        CancelToken cancel = new CancelToken();

        CompletableFuture<Void> future = transport.postSse(
                base + "/retry-after", "k", new JsonObject(), c -> { }, cancel);
        assertTrue(firstResponded.await(5, TimeUnit.SECONDS));
        Thread.sleep(150);
        cancel.cancel();

        Throwable err = future.handle((v, ex) -> ex).get(5, TimeUnit.SECONDS);
        assertInstanceOf(CancellationException.class, unwrap(err));
        assertEquals(1, requests.get());
    }
}
