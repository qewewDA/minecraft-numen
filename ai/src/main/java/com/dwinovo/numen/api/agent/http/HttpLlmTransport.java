package com.dwinovo.numen.api.agent.http;

import com.dwinovo.numen.api.ai.AiLog;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpResponse.BodySubscriber;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * HTTPS transport for OpenAI-protocol chat completions. Built on the JDK
 * {@code java.net.http.HttpClient} (Java 11+, daemon-threaded executor) so
 * we ship zero third-party HTTP dependencies.
 *
 * <h2>Two modes</h2>
 * <ul>
 *   <li>{@link #post}    — buffered: response JSON returned whole.
 *       Used historically; useful for non-streaming backends or debug.</li>
 *   <li>{@link #postSse} — streamed: caller passes a chunk-handler invoked
 *       once per parsed SSE event. Backend must respond with
 *       {@code text/event-stream}.</li>
 * </ul>
 *
 * <h2>Request id tagging</h2>
 * Every call gets a short sequential id ({@code lr-N}) logged on send, on
 * response status, and on each streamed chunk — makes it possible to follow
 * one specific request through the log when the agent loop has interleaved
 * activity from multiple Numenes or back-to-back retries.
 *
 * <h2>Error model</h2>
 * <ul>
 *   <li>2xx + streaming → caller's chunkHandler invoked, future completes
 *       when stream terminates (graceful {@code [DONE]} or stream close)</li>
 *   <li>non-2xx → future fails with {@link LlmHttpException} carrying the
 *       status code and full response body</li>
 *   <li>network / DNS / timeout → future fails with the wrapped IOException</li>
 *   <li>the caller's {@link CancelToken} cancelled → the SSE subscription is closed, no further
 *       chunk reaches the handler, no retry or pending backoff goes ahead, and the future fails
 *       with {@link CancellationException}</li>
 * </ul>
 */
public final class HttpLlmTransport {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(120);

    static final int MAX_BUFFERED_RESPONSE_BYTES = 16 * 1024 * 1024;
    static final int MAX_ERROR_BODY_BYTES = 1 * 1024 * 1024;
    static final int MAX_SSE_EVENT_CHARS = 8 * 1024 * 1024;
    private static final int SSE_BUFFER_SHRINK_THRESHOLD = 64 * 1024;
    private static final int MAX_LOG_BODY_CHARS = 500;
    private static final int MAX_LOG_TOOLS_CHARS = 2_000;
    private static final int MAX_ERROR_MESSAGE_BODY_CHARS = 500;

    private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)(Bearer\\s+)[^\\s\"',;\\]}]+");
    private static final Pattern SK_TOKEN = Pattern.compile("\\bsk-[A-Za-z0-9_-]{8,}");

    // Retry policy: the exact constants openai-python / openai-node / anthropic-sdk
    // ship (Stainless family): 2 retries, min(0.5s × 2ⁿ, 8s) backoff, ≤25% jitter.
    private static final int MAX_RETRIES = 2;
    private static final long INITIAL_RETRY_DELAY_MS = 500;
    private static final long MAX_RETRY_DELAY_MS = 8_000;
    /** Inter-chunk idle threshold. The JDK request timeout only covers up to response
     *  headers — a wedged SSE body otherwise hangs forever (openai-node has the same
     *  hole; openai-python's effective per-read ceiling is 600s). A healthy stream
     *  emits deltas/keepalives every few seconds; 90s is an order of magnitude above
     *  any legitimate gap. */
    private static final long SSE_IDLE_TIMEOUT_MS = 90_000;
    private static final ScheduledExecutorService IDLE_WATCHDOG = newWatchdog();

    private static ScheduledExecutorService newWatchdog() {
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "numen-sse-watchdog");
            t.setDaemon(true);
            return t;
        });
        // Ensure cancelled retry-backoff tasks drop their captured request body immediately.
        exec.setRemoveOnCancelPolicy(true);
        return exec;
    }

    private static final AtomicInteger REQUEST_ID_SOURCE = new AtomicInteger();

    private final HttpClient client;
    private final java.util.Map<String, String> extraHeaders;
    /** 鉴权头方言(x-api-key / Bearer ...),null = 传统 Bearer(用 postSse 的 apiKey 参数)。 */
    private final java.util.Map<String, String> authHeaders;
    private final int maxBufferedResponseBytes;
    private final int maxErrorBodyBytes;
    private final int maxSseEventChars;

    public HttpLlmTransport(String proxy, java.util.Map<String, String> extraHeaders) {
        this(proxy, extraHeaders, null);
    }

    /**
     * @param authHeaders 鉴权头方言,由 provider 给出({@code Authorization: Bearer}
     *                    或 {@code x-api-key} + 版本头等)。非 null 时优先于
     *                    {@code post/postSse} 的 apiKey 参数(后者仅为兼容保留)。
     */
    public HttpLlmTransport(String proxy, java.util.Map<String, String> extraHeaders,
                            java.util.Map<String, String> authHeaders) {
        this(proxy, extraHeaders, authHeaders,
                MAX_BUFFERED_RESPONSE_BYTES, MAX_ERROR_BODY_BYTES, MAX_SSE_EVENT_CHARS);
    }

    HttpLlmTransport(String proxy, java.util.Map<String, String> extraHeaders,
                     java.util.Map<String, String> authHeaders,
                     int maxBufferedResponseBytes, int maxErrorBodyBytes, int maxSseEventChars) {
        this.extraHeaders = extraHeaders == null ? java.util.Map.of() : extraHeaders;
        this.authHeaders = authHeaders;
        this.maxBufferedResponseBytes = maxBufferedResponseBytes;
        this.maxErrorBodyBytes = maxErrorBodyBytes;
        this.maxSseEventChars = maxSseEventChars;
        this.client = newClient(proxy);
    }

    /**
     * 与 LLM 请求同一套设置的 HTTP 客户端(HTTP/1.1、跟随重定向、可选代理)。型号目录的下载走同一个,
     * 代理的写法与解析只有这一处。
     */
    public static HttpClient newClient(String proxy) {
        HttpClient.Builder b = HttpClient.newBuilder()
            // 明文 http 下 JDK 默认发 h2c 升级头,自建服务端(Uvicorn 等)刷警告;钉死 1.1。
            .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL);
        java.net.ProxySelector ps = proxySelector(proxy);
        if (ps != null) b.proxy(ps);
        return b.build();
    }

    /** Parse a {@code host:port} (scheme optional) proxy into a selector, or null if blank/invalid. */
    static java.net.ProxySelector proxySelector(String proxy) {
        if (proxy == null || proxy.isBlank()) return null;
        try {
            String s = proxy.trim();
            int scheme = s.indexOf("://");
            if (scheme >= 0) s = s.substring(scheme + 3);
            s = stripAfterAuthority(s);
            if (s.indexOf('@') >= 0) {
                AiLog.LOG.warn("[numen-http] proxy credentials in '{}' are not supported — going direct",
                        redactProxy(proxy));
                return null;
            }
            int colon = s.lastIndexOf(':');
            if (colon < 0) return null;
            String host = s.substring(0, colon);
            int port = Integer.parseInt(s.substring(colon + 1));
            if (host.isBlank() || port < 1 || port > 65535) {
                AiLog.LOG.warn("[numen-http] invalid proxy '{}' (expected host:port) — going direct",
                        redactProxy(proxy));
                return null;
            }
            AiLog.LOG.info("[numen-http] routing LLM calls through proxy {}:{}", host, port);
            return java.net.ProxySelector.of(new java.net.InetSocketAddress(host, port));
        } catch (Exception e) {
            AiLog.LOG.warn("[numen-http] invalid proxy '{}' (expected host:port) — going direct",
                    redactProxy(proxy));
            return null;
        }
    }

    /**
     * POST a JSON body, get the whole JSON response back. Used for
     * non-streaming requests.
     */
    public CompletableFuture<JsonObject> post(String url, String apiKey, JsonObject body) {
        String requestId = nextRequestId();
        String bodyStr = body.toString();
        int bodyBytes = bodyStr.getBytes(StandardCharsets.UTF_8).length;
        long t0 = System.nanoTime();
        AiLog.LOG.debug("[numen-http][{}] POST {} ({} bytes, buffered)",
                requestId, redactUrl(url), bodyBytes);

        HttpRequest request;
        try {
            request = baseRequest(url, apiKey, "application/json", bodyStr);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(e);
        }
        BodyHandler<String> handler = ri -> ri.statusCode() / 100 == 2
                ? boundedStringSubscriber(maxBufferedResponseBytes, true)
                : boundedStringSubscriber(maxErrorBodyBytes, false);
        return client.sendAsync(request, handler)
                .thenCompose(resp -> interpretBuffered(requestId, t0, apiKey, resp));
    }

    /**
     * POST a JSON body, stream the response as SSE events into the
     * {@code chunkHandler}. The returned future completes when the stream
     * terminates normally; it fails with {@link LlmHttpException} if the
     * server replied non-2xx (in which case the chunk handler is never
     * invoked), and with {@link CancellationException} once {@code cancel} is cancelled.
     *
     * @param cancel cancelling it closes the stream: the handler is not called again and no
     *               retry (or backoff already waiting) goes ahead
     */
    public CompletableFuture<Void> postSse(String url, String apiKey, JsonObject body,
                                            Consumer<JsonObject> chunkHandler, CancelToken cancel) {
        if (cancel.isCancelled()) {
            return CompletableFuture.failedFuture(new CancellationException("request cancelled before sending"));
        }
        String bodyStr = body.toString();
        int bodyBytes = bodyStr.getBytes(StandardCharsets.UTF_8).length;
        return postSseAttempt(url, apiKey, body, bodyStr, bodyBytes, chunkHandler, cancel, 0);
    }

    /**
     * One attempt of the SSE POST, retrying itself for PRE-STREAM failures only —
     * the scope every major SDK uses: connect errors / timeouts before headers, and
     * retryable statuses (408/409/429/5xx, {@code x-should-retry} override) unless the provider
     * says the account is out of balance or quota ({@link QuotaExhausted}), with
     * {@code min(0.5s × 2ⁿ, 8s) × jitter} backoff and {@code Retry-After ≤ 60s}
     * honored. Once the first stream event reached the caller, a failure is NEVER
     * retried here (tokens were consumed) — it surfaces for the turn layer to
     * discard the partial and re-run the whole turn. An inter-chunk idle watchdog
     * ({@value #SSE_IDLE_TIMEOUT_MS}ms) kills a wedged stream — the JDK request
     * timeout only covers up to response HEADERS, so without this a half-dead
     * connection hangs the agent loop forever.
     *
     * <p>Cancellation reaches every stage of an attempt: before sending nothing goes out; while
     * waiting or streaming the exchange is cancelled and the subscriber stops reading; once the
     * exchange settles a cancelled token wins over retrying (and over the watchdog's idle verdict).
     */
    private CompletableFuture<Void> postSseAttempt(String url, String apiKey, JsonObject body,
                                                   String bodyStr, int bodyBytes,
                                                   Consumer<JsonObject> chunkHandler, CancelToken cancel,
                                                   int attempt) {
        if (cancel.isCancelled()) {
            return CompletableFuture.failedFuture(new CancellationException("request cancelled before sending"));
        }
        String requestId = nextRequestId() + (attempt > 0 ? "r" + attempt : "");
        long t0 = System.nanoTime();
        AtomicLong chunkCount = new AtomicLong();
        AtomicLong lastActivityNanos = new AtomicLong(System.nanoTime());
        java.util.concurrent.atomic.AtomicBoolean idleKilled = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicReference<Throwable> fatalStreamError = new AtomicReference<>();
        AtomicReference<CompletableFuture<HttpResponse<String>>> sendFutureRef = new AtomicReference<>();
        AiLog.LOG.debug("[numen-http][{}] POST {} ({} bytes, streaming)",
                requestId, redactUrl(url), bodyBytes);

        HttpRequest request;
        try {
            request = baseRequest(url, apiKey, "text/event-stream", bodyStr);
        } catch (IllegalArgumentException e) {
            return CompletableFuture.failedFuture(e);
        }

        // Branch on status: 2xx → SSE subscriber; non-2xx → bounded buffer so
        // we can surface the (typically JSON) error body in LlmHttpException.
        BodyHandler<String> handler = ri -> {
            if (ri.statusCode() / 100 == 2) {
                return new SseSubscriber(requestId, chunkHandler, chunkCount, lastActivityNanos,
                        cancel, maxSseEventChars, err -> {
                            fatalStreamError.compareAndSet(null, err);
                            CompletableFuture<HttpResponse<String>> pending = sendFutureRef.get();
                            if (pending != null) {
                                pending.cancel(true);
                            }
                        });
            }
            return boundedStringSubscriber(maxErrorBodyBytes, false);
        };

        CompletableFuture<HttpResponse<String>> sendFuture = client.sendAsync(request, handler);
        sendFutureRef.set(sendFuture);
        if (fatalStreamError.get() != null) {
            sendFuture.cancel(true);
        }
        // Cancelling the future returned by sendAsync aborts the exchange and closes the connection;
        // the handle below then sees the token and gives up instead of retrying.
        Runnable forgetCancel = cancel.onCancel(() -> sendFuture.cancel(true));
        // Idle watchdog: ANY received line (data, keepalive comment, blank) counts as
        // activity. A stream silent past the threshold is a half-dead connection —
        // cancel the exchange; the failure surfaces below tagged as idle.
        ScheduledFuture<?> watchdog = IDLE_WATCHDOG.scheduleWithFixedDelay(() -> {
            if ((System.nanoTime() - lastActivityNanos.get()) / 1_000_000 > SSE_IDLE_TIMEOUT_MS) {
                idleKilled.set(true);
                sendFuture.cancel(true);
            }
        }, 15, 15, java.util.concurrent.TimeUnit.SECONDS);

        return sendFuture.handle((resp, ex) -> {
            watchdog.cancel(false);
            forgetCancel.run();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            if (cancel.isCancelled()) {
                AiLog.LOG.info("[numen-http][{}] cancelled by caller in {}ms ({} chunks)",
                        requestId, elapsedMs, chunkCount.get());
                return CompletableFuture.<Void>failedFuture(new CancellationException("request cancelled"));
            }
            Throwable fatal = fatalStreamError.get();
            if (fatal != null) {
                AiLog.LOG.warn("[numen-http][{}] ✗ {} in {}ms ({} chunks)",
                        requestId, fatal, elapsedMs, chunkCount.get());
                return CompletableFuture.<Void>failedFuture(fatal);
            }
            if (ex != null) {
                Throwable cause = ex instanceof CompletionException && ex.getCause() != null
                        ? ex.getCause() : ex;
                if (idleKilled.get()) {
                    AiLog.LOG.warn("[numen-http][{}] ✗ SSE idle >{}ms after {} chunks — killed",
                            requestId, SSE_IDLE_TIMEOUT_MS, chunkCount.get());
                    cause = new IOException("SSE stream went silent for over "
                            + (SSE_IDLE_TIMEOUT_MS / 1000) + "s (half-dead connection)");
                }
                // Pre-stream connection failures retry; anything after the first
                // delivered chunk is the turn layer's decision.
                if (attempt < MAX_RETRIES && chunkCount.get() == 0) {
                    return retryAfterDelay(url, apiKey, body, bodyStr, bodyBytes, chunkHandler, cancel, attempt,
                            computeBackoffMs(attempt), requestId, String.valueOf(cause));
                }
                AiLog.LOG.warn("[numen-http][{}] ✗ {} in {}ms ({} chunks)",
                        requestId, cause, elapsedMs, chunkCount.get());
                return CompletableFuture.<Void>failedFuture(cause);
            }
            int status = resp.statusCode();
            if (status / 100 == 2) {
                AiLog.LOG.debug("[numen-http][{}] ✓ {} in {}ms, {} chunks",
                        requestId, status, elapsedMs, chunkCount.get());
                return CompletableFuture.completedFuture((Void) null);
            }
            String body2 = resp.body() == null ? "" : resp.body();
            AiLog.LOG.warn("[numen-http][{}] ✗ {} in {}ms — body: {}",
                    requestId, status, elapsedMs, redactLogBody(body2, apiKey));
            LlmHttpException refused = new LlmHttpException(status, body2, resp.uri().getHost());
            if (!shouldRetryStatus(status, resp.headers())) {
                logRejectedRequest(requestId, status, body, bodyBytes);
            }
            // 余额或额度用完是账户的状态,借着 429 回来也不是一时的拥堵:再发一次只会原样被拒
            if (attempt < MAX_RETRIES && shouldRetryStatus(status, resp.headers()) && !QuotaExhausted.is(refused)) {
                long delay = retryAfterMs(resp.headers())
                        .filter(v -> v > 0 && v <= 60_000)
                        .orElse(computeBackoffMs(attempt));
                return retryAfterDelay(url, apiKey, body, bodyStr, bodyBytes, chunkHandler, cancel, attempt,
                        delay, requestId, "HTTP " + status);
            }
            return CompletableFuture.<Void>failedFuture(refused);
        }).thenCompose(f -> f);
    }

    /**
     * Wait out the backoff, then run the next attempt. A cancel during the wait cancels the
     * scheduled task immediately (releasing the captured request body) and fails the returned
     * future at once.
     */
    private CompletableFuture<Void> retryAfterDelay(String url, String apiKey, JsonObject body,
                                                    String bodyStr, int bodyBytes,
                                                    Consumer<JsonObject> chunkHandler, CancelToken cancel,
                                                    int attempt, long delayMs, String requestId, String reason) {
        AiLog.LOG.warn("[numen-http][{}] retrying in {}ms (attempt {}/{}) — {}",
                requestId, delayMs, attempt + 1, MAX_RETRIES, reason);
        CompletableFuture<Void> next = new CompletableFuture<>();
        AtomicReference<ScheduledFuture<?>> scheduled = new AtomicReference<>();
        AtomicReference<Runnable> forgetRef = new AtomicReference<>(() -> { });
        Runnable forgetCancel = cancel.onCancel(() -> {
            ScheduledFuture<?> task = scheduled.getAndSet(null);
            if (task != null) {
                task.cancel(false);
            }
            next.completeExceptionally(new CancellationException("request cancelled during retry backoff"));
        });
        forgetRef.set(forgetCancel);
        if (next.isDone()) {
            forgetCancel.run();
            return next;
        }
        ScheduledFuture<?> task = IDLE_WATCHDOG.schedule(() -> {
            forgetRef.get().run();
            scheduled.set(null);
            if (next.isDone() || cancel.isCancelled()) {
                next.completeExceptionally(new CancellationException("request cancelled during retry backoff"));
                return;
            }
            postSseAttempt(url, apiKey, body, bodyStr, bodyBytes, chunkHandler, cancel, attempt + 1)
                    .whenComplete((v, err) -> {
                        if (err == null) {
                            next.complete(v);
                        } else {
                            next.completeExceptionally(err instanceof CompletionException && err.getCause() != null
                                    ? err.getCause() : err);
                        }
                    });
        }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (!scheduled.compareAndSet(null, task) || next.isDone()) {
            task.cancel(false);
            scheduled.set(null);
        }
        return next;
    }

    /** SDK-consensus retryable statuses: {@code x-should-retry} override first, then
     *  408 (request timeout), 409 (lock timeout), 429 (rate limit), all 5xx. */
    /**
     * 上游拒收时,把我们自己发的东西记下来。
     *
     * <p>只在<b>不会重试</b>的状态码上打——那一类的意思是"请求本身不对",证据就在请求里;
     * 限流和 5xx 是暂时性的,请求没毛病,打了只是噪音。
     *
     * <p>打的是<b>工具定义</b>而不是整个请求体:那是我们自己生成的部分,也是"某个字段不合上游
     * 口味"最常见的出处;对话正文是主人的内容,不往日志里搬。少了这一行,上游说"第 21630 个
     * 字符处不对"的时候,我们连自己发了什么都不知道。
     */
    private static void logRejectedRequest(String requestId, int status, JsonObject body, int bodyBytes) {
        JsonElement tools = body.get("tools");
        JsonElement modelEl = body.get("model");
        String model = modelEl != null && modelEl.isJsonPrimitive() ? modelEl.getAsString() : "?";
        int messages = body.has("messages") && body.get("messages").isJsonArray()
                ? body.getAsJsonArray("messages").size() : -1;
        AiLog.LOG.warn("[numen-http][{}] the request we sent was rejected — status={} model={} {} message(s),"
                        + " {} tool(s), body {} bytes",
                requestId, status, model,
                messages, tools != null && tools.isJsonArray() ? tools.getAsJsonArray().size() : 0,
                bodyBytes);
        if (tools != null && tools.isJsonArray() && !tools.getAsJsonArray().isEmpty()) {
            AiLog.LOG.warn("[numen-http][{}] the tool definitions sent with it: {}",
                    requestId, truncate(tools.toString(), MAX_LOG_TOOLS_CHARS));
        }
    }

    private static boolean shouldRetryStatus(int status, java.net.http.HttpHeaders headers) {
        var override = headers.firstValue("x-should-retry");
        if (override.isPresent()) {
            if ("true".equalsIgnoreCase(override.get())) return true;
            if ("false".equalsIgnoreCase(override.get())) return false;
        }
        return status == 408 || status == 409 || status == 429 || status >= 500;
    }

    /** Server-directed delay: {@code retry-after-ms} (float ms) first, then
     *  {@code retry-after} as float seconds; HTTP-date form is rare from LLM
     *  providers and deliberately unsupported. */
    private static java.util.Optional<Long> retryAfterMs(java.net.http.HttpHeaders headers) {
        try {
            var ms = headers.firstValue("retry-after-ms");
            if (ms.isPresent()) return java.util.Optional.of((long) Double.parseDouble(ms.get()));
            var s = headers.firstValue("retry-after");
            if (s.isPresent()) return java.util.Optional.of((long) (Double.parseDouble(s.get()) * 1000));
        } catch (NumberFormatException ignored) {
            // fall through to computed backoff
        }
        return java.util.Optional.empty();
    }

    /** {@code min(0.5s × 2ⁿ, 8s)} shaved by up to 25% jitter — the exact Stainless-SDK curve. */
    private static long computeBackoffMs(int attempt) {
        double sleepMs = Math.min(INITIAL_RETRY_DELAY_MS * Math.pow(2.0, attempt), MAX_RETRY_DELAY_MS);
        return (long) (sleepMs * (1.0 - 0.25 * java.util.concurrent.ThreadLocalRandom.current().nextDouble()));
    }

    // ---- internals ----

    private HttpRequest baseRequest(String url, String apiKey, String accept, String body) {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(REQUEST_TIMEOUT);
        extraHeaders.forEach(b::header);   // per-site headers (e.g. OpenRouter Referer / Title)
        if (authHeaders != null) {
            authHeaders.forEach(b::header);            // provider 的鉴权方言
        } else {
            b.header("Authorization", "Bearer " + apiKey);  // 传统缺省
        }
        return b.header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", accept)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
    }

    private static CompletableFuture<JsonObject> interpretBuffered(String requestId, long t0, String apiKey,
                                                                    HttpResponse<String> resp) {
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        int status = resp.statusCode();
        String body = resp.body() == null ? "" : resp.body();
        if (status / 100 != 2) {
            AiLog.LOG.warn("[numen-http][{}] ✗ {} in {}ms — body: {}",
                    requestId, status, elapsedMs, redactLogBody(body, apiKey));
            return CompletableFuture.failedFuture(new LlmHttpException(status, body, resp.uri().getHost()));
        }
        AiLog.LOG.debug("[numen-http][{}] ✓ {} in {}ms ({} chars)",
                requestId, status, elapsedMs, body.length());
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            return CompletableFuture.completedFuture(obj);
        } catch (RuntimeException ex) {
            String redactedMessage = redactSecrets(ex.getMessage(), apiKey);
            String redactedBody = redactSecrets(body, apiKey);
            return CompletableFuture.failedFuture(
                    new LlmHttpException(status, "response is not a JSON object: "
                            + truncate(redactedMessage, 200)
                            + "; body: " + truncate(redactedBody, MAX_ERROR_MESSAGE_BODY_CHARS), resp.uri().getHost()));
        }
    }

    private static String nextRequestId() {
        return "lr-" + REQUEST_ID_SOURCE.incrementAndGet();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }

    private static String redactLogBody(String body, String apiKey) {
        return truncate(redactSecrets(truncate(body, MAX_LOG_BODY_CHARS + 256), apiKey), MAX_LOG_BODY_CHARS);
    }

    static String redactSecrets(String text, String apiKey) {
        if (text == null || text.isEmpty()) return "";
        String out = text;
        if (apiKey != null) {
            String key = apiKey.strip();
            if (key.length() >= 4) {
                out = out.replace(key, "***");
            }
        }
        out = BEARER_TOKEN.matcher(out).replaceAll("$1***");
        out = SK_TOKEN.matcher(out).replaceAll("sk-***");
        return out;
    }

    public static String redactUrl(String url) {
        if (url == null) return "";
        String s = url.trim();
        int q = s.indexOf('?');
        int f = s.indexOf('#');
        int cut = q < 0 ? f : (f < 0 ? q : Math.min(q, f));
        if (cut >= 0) {
            s = s.substring(0, cut);
        }
        return maskAuthorityUserInfo(s);
    }

    public static String redactProxy(String proxy) {
        return redactUrl(proxy);
    }

    private static String stripAfterAuthority(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                return s.substring(0, i);
            }
        }
        return s;
    }

    private static String maskAuthorityUserInfo(String s) {
        int scheme = s.indexOf("://");
        int authStart = scheme >= 0 ? scheme + 3 : 0;
        int authEnd = s.length();
        for (int i = authStart; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                authEnd = i;
                break;
            }
        }
        int at = s.lastIndexOf('@', authEnd - 1);
        if (at >= authStart) {
            return s.substring(0, authStart) + "***@" + s.substring(at + 1);
        }
        return s;
    }

    static BodySubscriber<String> boundedStringSubscriber(int maxBytes, boolean failOnOverflow) {
        return new BoundedBodySubscriber(maxBytes, failOnOverflow);
    }

    /**
     * Bounded UTF-8 response subscriber. Reads one batch at a time and either fails with
     * {@link IOException} (used for 2xx buffered JSON) or truncates and cancels the subscription
     * (used for non-2xx error bodies) once {@code maxBytes} is exceeded.
     */
    private static final class BoundedBodySubscriber implements BodySubscriber<String> {

        private final int maxBytes;
        private final boolean failOnOverflow;
        private final CompletableFuture<String> body = new CompletableFuture<>();
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        private boolean done;

        BoundedBodySubscriber(int maxBytes, boolean failOnOverflow) {
            this.maxBytes = maxBytes;
            this.failOnOverflow = failOnOverflow;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            this.subscription = s;
            s.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (done) return;
            for (ByteBuffer buf : items) {
                int remaining = buf.remaining();
                if (remaining == 0) continue;
                int space = maxBytes - out.size();
                if (remaining > space) {
                    if (failOnOverflow) {
                        done = true;
                        subscription.cancel();
                        body.completeExceptionally(
                                new IOException("response body exceeded " + maxBytes + " bytes"));
                        return;
                    }
                    if (space > 0) {
                        byte[] chunk = new byte[space];
                        buf.get(chunk);
                        out.write(chunk, 0, space);
                    }
                    done = true;
                    subscription.cancel();
                    body.complete(out.toString(StandardCharsets.UTF_8) + "...[truncated]");
                    return;
                }
                byte[] chunk = new byte[remaining];
                buf.get(chunk);
                out.write(chunk, 0, remaining);
            }
            if (!done) {
                subscription.request(1);
            }
        }

        @Override
        public void onError(Throwable t) {
            if (done) return;
            done = true;
            body.completeExceptionally(t);
        }

        @Override
        public void onComplete() {
            if (done) return;
            done = true;
            body.complete(out.toString(StandardCharsets.UTF_8));
        }

        @Override
        public java.util.concurrent.CompletionStage<String> getBody() {
            return body;
        }
    }

    /**
     * Server-Sent Events subscriber. Buffers data lines per event (events
     * are blank-line separated, lines start with {@code data: }), parses
     * each completed event as JSON, and feeds it to the chunk handler.
     *
     * <h2>Multiline data handling</h2>
     * SSE spec allows multiple {@code data:} lines per event (concatenated
     * with {@code \n} between them when the event fires). OpenAI / DeepSeek
     * use single-line data exclusively, but we handle multiline for spec
     * compliance.
     *
     * <h2>{@code [DONE]} sentinel</h2>
     * OpenAI's stream terminates with {@code data: [DONE]\n\n}; we
     * specifically skip parsing that as JSON.
     *
     * <h2>Cancellation</h2>
     * The caller's {@link CancelToken} cancels the subscription (the stream stops being read and the
     * connection is closed), and every line or event that still arrives after the cancel is dropped
     * — the handler never sees a chunk once the caller gave the request up.
     */
    static final class SseSubscriber implements BodySubscriber<String> {

        private static final String DATA = "data:";
        // Decode into fixed-size windows. A line subscriber buffers an entire unterminated
        // line before invoking us, too late to enforce the event limit.
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE);
        private final ByteBuffer bytes = ByteBuffer.allocate(4096);
        private final CharBuffer chars = CharBuffer.allocate(4096);
        private final CompletableFuture<String> body = new CompletableFuture<>();
        private int lineChars;
        private boolean dataLine = true;
        private boolean afterCr;
        private boolean firstChar = true;
        private final String requestId;
        private final Consumer<JsonObject> handler;
        private final AtomicLong chunkCount;
        /** Stamped on EVERY received line (data, keepalive comment, blank) — the idle
         *  watchdog's liveness signal. */
        private final AtomicLong lastActivityNanos;
        private final CancelToken cancel;
        private final int maxEventChars;
        private final Consumer<Throwable> onFatal;
        private StringBuilder buffer = new StringBuilder();
        private Flow.Subscription subscription;
        private Runnable forgetCancel = () -> { };

        SseSubscriber(String requestId, Consumer<JsonObject> handler, AtomicLong chunkCount,
                      AtomicLong lastActivityNanos, CancelToken cancel,
                      int maxEventChars, Consumer<Throwable> onFatal) {
            this.requestId = requestId;
            this.handler = handler;
            this.chunkCount = chunkCount;
            this.lastActivityNanos = lastActivityNanos;
            this.cancel = cancel;
            this.maxEventChars = maxEventChars;
            this.onFatal = onFatal;
        }

        @Override
        public CompletableFuture<String> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription s) {
            this.subscription = s;
            forgetCancel = cancel.onCancel(() -> {
                body.cancel(false);
                s.cancel();
            });
            if (!body.isDone()) {
                s.request(1);
            }
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            for (ByteBuffer item : items) {
                while (item.hasRemaining()) {
                    if (body.isDone() || cancel.isCancelled()) return;
                    int n = Math.min(item.remaining(), bytes.remaining());
                    bytes.put(item.slice(item.position(), n));
                    item.position(item.position() + n);
                    decode(false);
                }
            }
            if (!body.isDone() && !cancel.isCancelled()) subscription.request(1);
        }

        private void decode(boolean end) {
            bytes.flip();
            // UTF-8 never produces more UTF-16 code units than input bytes, and has no
            // final shift sequence. compact() carries an incomplete code point across reads.
            decoder.decode(bytes, chars.clear(), end);
            bytes.compact();
            chars.flip();
            while (chars.hasRemaining() && !body.isDone()) {
                acceptChar(chars.get());
            }
        }

        private void acceptChar(char ch) {
            if (firstChar) {
                firstChar = false;
                if (ch == '\uFEFF') return;
            }
            boolean skipLf = afterCr && ch == '\n';
            afterCr = ch == '\r';
            if (skipLf) return;
            if (ch == '\r' || ch == '\n') {
                lastActivityNanos.set(System.nanoTime());
                if (lineChars == 0) flushEvent();
                lineChars = 0;
                dataLine = true;
                return;
            }
            int index = lineChars++;
            if (index < DATA.length()) {
                dataLine &= ch == DATA.charAt(index);
                if (dataLine && lineChars == DATA.length() && !buffer.isEmpty()) appendData('\n');
            } else if (dataLine) {
                // Only the first optional space is part of the SSE framing.
                if (index != DATA.length() || ch != ' ') appendData(ch);
            } else if ((long) lineChars > (long) maxEventChars + DATA.length() + 1) {
                // Comments and ignored fields have no payload buffer, but still need a line limit.
                overflow();
            }
        }

        private void appendData(char ch) {
            if (buffer.length() >= maxEventChars) overflow();
            else buffer.append(ch);
        }

        private void overflow() {
            forgetCancel.run();
            buffer = new StringBuilder();
            IOException overflow = new IOException("SSE event exceeded " + maxEventChars + " chars");
            onFatal.accept(overflow);
            body.completeExceptionally(overflow);
            subscription.cancel();
        }

        @Override
        public void onError(Throwable t) {
            forgetCancel.run();
            if (!body.completeExceptionally(t) || cancel.isCancelled()) {
                return;   // the caller or overflow guard closed it; the transport logs once
            }
            AiLog.LOG.warn("[numen-http][{}] SSE stream error: {}",
                    requestId, t.getClass().getSimpleName() + ": " + t.getMessage());
        }

        @Override
        public void onComplete() {
            forgetCancel.run();
            if (!body.isDone() && !cancel.isCancelled()) {
                decode(true);
                flushEvent();
            }
            body.complete("");
        }

        private void flushEvent() {
            if (buffer.length() == 0) return;
            String data = buffer.toString();
            if (buffer.capacity() > SSE_BUFFER_SHRINK_THRESHOLD) {
                buffer = new StringBuilder();
            } else {
                buffer.setLength(0);
            }
            if ("[DONE]".equals(data) || cancel.isCancelled()) return;
            JsonObject obj;
            try {
                obj = JsonParser.parseString(data).getAsJsonObject();
            } catch (RuntimeException ex) {
                AiLog.LOG.warn("[numen-http][{}] ignoring malformed SSE chunk ({} chars): {}",
                        requestId, data.length(), ex.getMessage());
                return;
            }
            if (cancel.isCancelled()) return;
            chunkCount.incrementAndGet();
            try {
                handler.accept(obj);
            } catch (RuntimeException ex) {
                AiLog.LOG.warn("[numen-http][{}] SSE chunk handler failed ({} chars): {}",
                        requestId, data.length(), ex.getClass().getSimpleName() + ": " + ex.getMessage());
            }
        }
    }
}
