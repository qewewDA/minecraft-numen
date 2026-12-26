package com.dwinovo.numen.mcp;

import com.dwinovo.numen.api.store.Io;
import com.dwinovo.numen.mcp.client.ClientTransport;
import com.dwinovo.numen.mcp.client.HttpClientTransport;
import com.dwinovo.numen.mcp.client.McpServerSpec;
import com.dwinovo.numen.mcp.client.auth.Challenge;
import com.dwinovo.numen.mcp.client.auth.CredentialStore;
import com.dwinovo.numen.mcp.client.auth.McpOAuth;
import com.dwinovo.numen.mcp.rpc.RpcError;
import com.dwinovo.numen.mcp.rpc.RpcException;
import com.dwinovo.numen.mcp.rpc.RpcMessage;
import com.dwinovo.numen.mcp.rpc.Sse;
import com.dwinovo.numen.mcp.server.McpAudit;
import com.dwinovo.numen.mcp.server.McpConfig;
import com.dwinovo.numen.mcp.server.McpEndpoint;
import com.dwinovo.numen.mcp.server.McpHost;
import com.dwinovo.numen.mcp.server.McpLimits;
import com.dwinovo.numen.mcp.server.McpPresence;
import com.dwinovo.numen.mcp.server.McpStrangers;
import com.dwinovo.numen.mcp.server.McpToken;
import com.dwinovo.numen.mcp.server.McpTokens;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Security hardening tests covering JSON-RPC number bombs, response/SSE bounds, retry clamping,
 * batch size limits, bounded thread pools, SSE no-progress retry caps, and OAuth URL validation.
 */
class McpSecurityHardeningTest {

    private static final UUID OWNER = UUID.fromString("00000000-0000-0000-0000-0000000000b1");

    @TempDir
    Path tempDir;

    // ---- RpcMessage ----

    @Test
    void exponentBombIdFailsFastWithInvalidRequest() {
        long start = System.nanoTime();
        RpcException thrown = assertThrows(RpcException.class,
                () -> RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":1e99999999,\"method\":\"ping\"}"));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals(RpcError.INVALID_REQUEST, thrown.error().code());
        assertTrue(elapsedMs < 500, "expected fast rejection, took " + elapsedMs + " ms");
    }

    @Test
    void nonFiniteAndOverflowErrorCodesAndIdsAreRejected() {
        JsonObject nanId = new JsonObject();
        nanId.addProperty("jsonrpc", "2.0");
        nanId.addProperty("id", Double.NaN);
        nanId.addProperty("method", "ping");
        assertEquals(RpcError.INVALID_REQUEST,
                assertThrows(RpcException.class, () -> RpcMessage.of(nanId)).error().code());

        JsonObject infId = new JsonObject();
        infId.addProperty("jsonrpc", "2.0");
        infId.addProperty("id", Double.POSITIVE_INFINITY);
        infId.addProperty("method", "ping");
        assertEquals(RpcError.INVALID_REQUEST,
                assertThrows(RpcException.class, () -> RpcMessage.of(infId)).error().code());

        RpcException hugeErrCode = assertThrows(RpcException.class,
                () -> RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":1e99999999,\"message\":\"x\"}}"));
        assertEquals(RpcError.INVALID_REQUEST, hugeErrCode.error().code());

        RpcException overflowErrCode = assertThrows(RpcException.class,
                () -> RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":999999999999,\"message\":\"x\"}}"));
        assertEquals(RpcError.INVALID_REQUEST, overflowErrCode.error().code());
    }

    @Test
    void normalNumericIdsCanonicalizeProperly() throws Exception {
        RpcMessage.Request r1 = assertInstanceOf(RpcMessage.Request.class,
                RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":42.0,\"method\":\"ping\"}"));
        assertEquals(new JsonPrimitive(42L), r1.id());

        RpcMessage.Request r2 = assertInstanceOf(RpcMessage.Request.class,
                RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":1.5,\"method\":\"ping\"}"));
        assertEquals("1.5", r2.id().getAsString());
    }

    @Test
    void nineteenDigitOverflowIdMatchesTwentyDigitFallback() throws Exception {
        RpcMessage.Request maxLong = assertInstanceOf(RpcMessage.Request.class,
                RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":9223372036854775807,\"method\":\"ping\"}"));
        assertEquals(new JsonPrimitive(Long.MAX_VALUE), maxLong.id());

        RpcMessage.Request over19 = assertInstanceOf(RpcMessage.Request.class,
                RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":9223372036854775808,\"method\":\"ping\"}"));
        assertEquals("9223372036854775808", over19.id().getAsString());

        RpcMessage.Request under19 = assertInstanceOf(RpcMessage.Request.class,
                RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":-9223372036854775809,\"method\":\"ping\"}"));
        assertEquals("-9223372036854775809", under19.id().getAsString());

        RpcMessage.Request over20 = assertInstanceOf(RpcMessage.Request.class,
                RpcMessage.decode("{\"jsonrpc\":\"2.0\",\"id\":10000000000000000000,\"method\":\"ping\"}"));
        assertEquals("10000000000000000000", over20.id().getAsString());
    }

    // ---- Sse ----

    @Test
    void sseRejectsOversizedLineAndOversizedEventData() {
        String hugeLine = "data: " + "a".repeat(Sse.MAX_LINE_CHARS + 1) + "\n\n";
        try (Sse.Reader reader = new Sse.Reader(new ByteArrayInputStream(hugeLine.getBytes(StandardCharsets.UTF_8)))) {
            assertThrows(IOException.class, reader::next);
        } catch (IOException ignored) {
            // close failure not expected
        }

        StringBuilder multi = new StringBuilder();
        String chunk = "b".repeat(512 * 1024);
        for (int i = 0; i < 9; i++) {
            multi.append("data: ").append(chunk).append('\n');
        }
        multi.append('\n');
        try (Sse.Reader reader = new Sse.Reader(new ByteArrayInputStream(multi.toString().getBytes(StandardCharsets.UTF_8)))) {
            assertThrows(IOException.class, reader::next);
        } catch (IOException ignored) {
            // close failure not expected
        }
    }

    @Test
    void sseRetryClampsZeroOversizedAndOverflowValues() throws Exception {
        assertEquals(Sse.MIN_RETRY_MS, readRetry("retry: 0\n\n"));
        assertEquals(Sse.MIN_RETRY_MS, readRetry("retry: 10\n\n"));
        assertEquals(500L, readRetry("retry: 500\n\n"));
        assertEquals(Sse.MAX_RETRY_MS, readRetry("retry: 999999\n\n"));
        assertEquals(Sse.MAX_RETRY_MS, readRetry("retry: 999999999999999999999999999999\n\n"));
    }

    private static long readRetry(String stream) throws IOException {
        try (Sse.Reader reader = new Sse.Reader(new ByteArrayInputStream(stream.getBytes(StandardCharsets.UTF_8)))) {
            reader.next();
            return reader.retry();
        }
    }

    // ---- HttpClientTransport & OAuthHttp ----

    @Test
    void httpClientTransportRejectsOversizedJsonBody() throws Exception {
        byte[] oversized = new byte[(4 << 20) + 16];
        for (int i = 0; i < oversized.length; i++) {
            oversized[i] = ' ';
        }
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, oversized.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(oversized);
            } catch (IOException ignored) {
                // client closed stream early once cap was hit
            } finally {
                ex.close();
            }
        });
        server.start();
        try {
            HttpClientTransport transport = new HttpClientTransport(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"),
                    Duration.ofSeconds(5),
                    HttpClientTransport.Authorization.NONE);
            CountDownLatch failed = new CountDownLatch(1);
            AtomicReference<IOException> error = new AtomicReference<>();
            transport.open(new ClientTransport.Inbound() {
                @Override
                public void message(RpcMessage message) { }

                @Override
                public void lost(JsonPrimitive requestId, IOException why) {
                    error.set(why);
                    failed.countDown();
                }
            });
            transport.send(new RpcMessage.Request(new JsonPrimitive(1L), "ping", new JsonObject()));
            assertTrue(failed.await(10, TimeUnit.SECONDS));
            assertTrue(error.get().getMessage().contains("exceeds maximum size"), error.get().getMessage());
            transport.close();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void httpClientTransportStopsReconnectingAfterConsecutiveNoProgressRetries() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", ex -> {
            requests.incrementAndGet();
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            byte[] priming = "id: e1\nretry: 100\ndata: \n\n".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, priming.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(priming);
            } finally {
                ex.close();
            }
        });
        server.start();
        try {
            HttpClientTransport transport = new HttpClientTransport(
                    URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"),
                    Duration.ofSeconds(5),
                    HttpClientTransport.Authorization.NONE);
            CountDownLatch failed = new CountDownLatch(1);
            AtomicReference<IOException> error = new AtomicReference<>();
            transport.open(new ClientTransport.Inbound() {
                @Override
                public void message(RpcMessage message) { }

                @Override
                public void lost(JsonPrimitive requestId, IOException why) {
                    error.set(why);
                    failed.countDown();
                }
            });
            transport.send(new RpcMessage.Request(new JsonPrimitive(1L), "ping", new JsonObject()));
            assertTrue(failed.await(10, TimeUnit.SECONDS));
            assertTrue(error.get().getMessage().contains("failed to make progress"), error.get().getMessage());
            // 1 initial POST + 5 resumed GETs
            assertEquals(6, requests.get());
            transport.close();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oauthRejectsOversizedResourceMetadataBody() throws Exception {
        byte[] oversized = new byte[(4 << 20) + 16];
        for (int i = 0; i < oversized.length; i++) {
            oversized[i] = ' ';
        }
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/.well-known/oauth-protected-resource", ex -> {
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, oversized.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(oversized);
            } catch (IOException ignored) {
                // client closed stream early once cap was hit
            } finally {
                ex.close();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            McpOAuth oauth = new McpOAuth(memoryStore(), System::currentTimeMillis);
            McpServerSpec spec = new McpServerSpec("local", base + "/mcp", Map.of(), "", "", true, 5, 5);
            IllegalStateException thrown = assertThrows(IllegalStateException.class,
                    () -> oauth.authorize(spec, Challenge.NONE, url -> { }));
            assertTrue(thrown.getMessage().contains("exceeds maximum size"), thrown.getMessage());
        } finally {
            server.stop(0);
        }
    }

    // ---- StreamableHttp & McpThreads ----

    @Test
    void streamableHttpRejectsBatchesOverSixtyFour() throws Exception {
        AtomicLong now = new AtomicLong(1_000_000L);
        Io io = Io.direct(e -> { throw e; });
        McpTokens tokens = new McpTokens(tempDir, io, now::get);
        McpPresence presence = new McpPresence(now::get);
        McpAudit audit = new McpAudit(tempDir, io);
        McpStrangers strangers = new McpStrangers(audit, now::get);
        McpConfig config = new McpConfig(true, McpConfig.LOOPBACK, 0, 30, List.of(), McpConfig.Limits.DEFAULT);
        McpHost host = new McpHost() {
            @Override
            public Identity identity() {
                byte[] png = new byte[24];
                png[19] = 16;
                png[23] = 16;
                return new Identity("test", "Test", "desc", "1", png);
            }

            @Override
            public String instructions() {
                return "";
            }

            @Override
            public List<ToolInfo> tools(McpToken who) {
                return List.of();
            }

            @Override
            public Result call(McpToken who, String tool, String argsJson, int timeoutSeconds, Progress progress) {
                return Result.text("ok", false);
            }
        };
        McpEndpoint endpoint = new McpEndpoint(config, tokens, new McpLimits(config.limits(), now::get),
                audit, strangers, presence, host);
        endpoint.start();
        try {
            String secret = tokens.issue(OWNER, McpToken.Role.BRAIN, McpToken.Scope.ALL, "", 0).secret();
            String url = "http://127.0.0.1:" + endpoint.port() + "/mcp";
            HttpClient client = HttpClient.newHttpClient();

            String init = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                    + "\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},"
                    + "\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}";
            HttpResponse<String> initResp = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + secret)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(init))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, initResp.statusCode());
            String session = initResp.headers().firstValue("Mcp-Session-Id").orElseThrow();

            StringBuilder batch = new StringBuilder("[");
            for (int i = 0; i < 65; i++) {
                if (i > 0) {
                    batch.append(',');
                }
                batch.append("{\"jsonrpc\":\"2.0\",\"id\":").append(i + 2).append(",\"method\":\"ping\"}");
            }
            batch.append(']');

            HttpResponse<String> batchResp = client.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + secret)
                    .header("Mcp-Session-Id", session)
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(batch.toString()))
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, batchResp.statusCode());
            assertTrue(batchResp.body().contains("batch size"), batchResp.body());
        } finally {
            endpoint.stop();
        }
    }

    @Test
    void mcpThreadsRejectsTasksBeyondMaxPoolSize() throws Exception {
        ExecutorService pool = McpThreads.perTask("hardening-test-");
        CountDownLatch started = new CountDownLatch(McpThreads.MAX_THREADS);
        CountDownLatch release = new CountDownLatch(1);
        try {
            for (int i = 0; i < McpThreads.MAX_THREADS; i++) {
                pool.execute(() -> {
                    started.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertThrows(RejectedExecutionException.class, () -> pool.execute(() -> { }));
        } finally {
            release.countDown();
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    // ---- OAuth URL validation ----

    @Test
    void oauthRejectsUnsafeSchemesAndNonLoopbackPlainHttp() {
        McpOAuth oauth = new McpOAuth(memoryStore(), System::currentTimeMillis);

        McpServerSpec jsSpec = new McpServerSpec("js", "javascript:alert(1)", Map.of(), "", "", true, 5, 5);
        assertThrows(IllegalArgumentException.class,
                () -> oauth.authorize(jsSpec, Challenge.NONE, url -> { }));

        McpServerSpec fileSpec = new McpServerSpec("file", "file:///etc/passwd", Map.of(), "", "", true, 5, 5);
        assertThrows(IllegalArgumentException.class,
                () -> oauth.authorize(fileSpec, Challenge.NONE, url -> { }));

        McpServerSpec httpRemote = new McpServerSpec("remote", "http://evil.example/mcp", Map.of(), "", "", true, 5, 5);
        assertThrows(IllegalArgumentException.class,
                () -> oauth.authorize(httpRemote, Challenge.NONE, url -> { }));

        McpServerSpec httpsRemote = new McpServerSpec("remote", "https://api.example/mcp", Map.of(), "", "", true, 5, 5);
        Challenge loopbackMeta = Challenge.parse(List.of(
                "Bearer resource_metadata=\"https://127.0.0.1/.well-known/oauth-protected-resource\""));
        assertThrows(IllegalArgumentException.class,
                () -> oauth.authorize(httpsRemote, loopbackMeta, url -> { }));

        Challenge linkLocalMeta = Challenge.parse(List.of(
                "Bearer resource_metadata=\"https://169.254.169.254/latest/meta-data/\""));
        assertThrows(IllegalArgumentException.class,
                () -> oauth.authorize(httpsRemote, linkLocalMeta, url -> { }));

        Challenge fileMeta = Challenge.parse(List.of(
                "Bearer resource_metadata=\"file:///etc/passwd\""));
        assertThrows(IllegalArgumentException.class,
                () -> oauth.authorize(httpsRemote, fileMeta, url -> { }));
    }

    @Test
    void oauthAllowsLoopbackHttpAndRejectsUnsafeAuthorizationEndpoint() throws Exception {
        AtomicReference<String> baseRef = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/.well-known/oauth-protected-resource", ex -> {
            String body = "{\"authorization_servers\":[\"" + baseRef.get() + "/as\"]}";
            sendJson(ex, body);
        });
        server.createContext("/.well-known/oauth-authorization-server/as", ex -> {
            String body = "{\"issuer\":\"" + baseRef.get() + "/as\","
                    + "\"authorization_endpoint\":\"javascript:alert(1)\","
                    + "\"token_endpoint\":\"" + baseRef.get() + "/as/token\","
                    + "\"code_challenge_methods_supported\":[\"S256\"]}";
            sendJson(ex, body);
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            baseRef.set(base);
            McpOAuth oauth = new McpOAuth(memoryStore(), System::currentTimeMillis);
            McpServerSpec spec = new McpServerSpec("local", base + "/mcp", Map.of(), "", "", true, 5, 5);
            Exception thrown = assertThrows(
                    Exception.class,
                    () -> oauth.authorize(spec, Challenge.NONE, url -> { }));
            assertEquals("OAuthException", thrown.getClass().getSimpleName());
            assertTrue(thrown.getMessage().contains("unsafe authorization_endpoint"), thrown.getMessage());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void oauthRejectsPrivateDiscoveredEndpointsForRemoteServersAndAllowsLoopbackForLocalServers() throws Throwable {
        Class<?> discovery = Class.forName("com.dwinovo.numen.mcp.client.auth.Discovery");
        var validate = discovery.getDeclaredMethod("validateEndpointUrl", String.class, String.class, boolean.class);
        validate.setAccessible(true);

        for (String privateUrl : List.of(
                "https://127.0.0.1/as",
                "https://169.254.169.254/latest/meta-data/",
                "https://10.0.0.1/as",
                "https://172.16.0.1/as",
                "https://192.168.1.1/as",
                "https://[::1]/as",
                "https://[fc00::1]/as",
                "https://[fe80::1]/as")) {
            Throwable thrown = assertThrows(Throwable.class,
                    () -> invokeUnwrapped(validate, null, privateUrl, "authorization_servers", false));
            assertInstanceOf(IllegalArgumentException.class, thrown);
            assertTrue(thrown.getMessage().contains("authorization_servers"), thrown.getMessage());
        }

        Class<?> asClass = Class.forName("com.dwinovo.numen.mcp.client.auth.AuthorizationServer");
        var parse = asClass.getDeclaredMethod("parse", JsonObject.class, boolean.class);
        parse.setAccessible(true);

        JsonObject badAuth = authServerJson(
                "https://auth.example/as",
                "https://169.254.169.254/auth",
                "https://auth.example/token",
                null);
        Throwable authErr = assertThrows(Throwable.class, () -> invokeUnwrapped(parse, null, badAuth, false));
        assertEquals("OAuthException", authErr.getClass().getSimpleName());
        assertTrue(authErr.getMessage().contains("unsafe authorization_endpoint"), authErr.getMessage());

        JsonObject badToken = authServerJson(
                "https://auth.example/as",
                "https://auth.example/auth",
                "https://127.0.0.1/token",
                null);
        Throwable tokenErr = assertThrows(Throwable.class, () -> invokeUnwrapped(parse, null, badToken, false));
        assertEquals("OAuthException", tokenErr.getClass().getSimpleName());
        assertTrue(tokenErr.getMessage().contains("unsafe token_endpoint"), tokenErr.getMessage());

        JsonObject badReg = authServerJson(
                "https://auth.example/as",
                "https://auth.example/auth",
                "https://auth.example/token",
                "https://10.0.0.5/register");
        Throwable regErr = assertThrows(Throwable.class, () -> invokeUnwrapped(parse, null, badReg, false));
        assertEquals("OAuthException", regErr.getClass().getSimpleName());
        assertTrue(regErr.getMessage().contains("unsafe registration_endpoint"), regErr.getMessage());

        JsonObject localAs = authServerJson(
                "http://127.0.0.1:8080/as",
                "http://127.0.0.1:8080/auth",
                "http://127.0.0.1:8080/token",
                "http://127.0.0.1:8080/register");
        Object parsedLocal = invokeUnwrapped(parse, null, localAs, true);
        assertEquals(asClass, parsedLocal.getClass());
    }

    private static JsonObject authServerJson(String issuer, String auth, String token, String register) {
        JsonObject json = new JsonObject();
        json.addProperty("issuer", issuer);
        json.addProperty("authorization_endpoint", auth);
        json.addProperty("token_endpoint", token);
        if (register != null) {
            json.addProperty("registration_endpoint", register);
        }
        return json;
    }

    private static Object invokeUnwrapped(java.lang.reflect.Method method, Object target, Object... args)
            throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange ex, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        } finally {
            ex.close();
        }
    }

    private static CredentialStore memoryStore() {
        Map<String, String> map = new HashMap<>();
        return new CredentialStore() {
            @Override
            public String get(String key) {
                return map.get(key);
            }

            @Override
            public void put(String key, String value) {
                map.put(key, value);
            }

            @Override
            public void remove(String key) {
                map.remove(key);
            }
        };
    }
}
