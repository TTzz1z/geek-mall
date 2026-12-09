package com.geekmall.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** One process per acceptance run. Reservations are never refunded, even after transport failures. */
@Component
class ModelBudgetProxy {
    enum Mode { APPLICATION, DETERMINISTIC, REMOTE_EVAL }

    // Peak cache-miss Flash pricing, USD 0.30 and 1.20 per million tokens (2026-12-09).
    // Units are tenths of a microdollar. See https://api-docs.deepseek.com/quick_start/pricing/
    private static final long INPUT_RATE = 3;
    private static final long OUTPUT_RATE = 12;
    private static final long COST_LIMIT = 500_000;
    private static final int REQUEST_LIMIT = 8;
    private static final int INPUT_LIMIT = 32_768;
    private static final int OUTPUT_LIMIT = 512;
    private static final Set<String> MODELS = Set.of("deepseek-flash", "deepseek-v4-flash");
    private static final Set<String> CHAT_FIELDS = Set.of(
            "model", "messages", "temperature", "max_tokens", "stream", "stream_options", "response_format");

    private final Mode mode;
    private final Transport transport;
    private int requests;
    private long reserved;

    @org.springframework.beans.factory.annotation.Autowired
    ModelBudgetProxy(@Value("${geek.llm.budget-mode:APPLICATION}") Mode mode) {
        this.mode = mode;
        var http = new OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
                .proxy(java.net.Proxy.NO_PROXY).build();
        this.transport = (endpoint, apiKey, bytes, timeoutMs, streaming) -> {
            var data = RequestBody.create(bytes, MediaType.get("application/json"));
            var oneShot = new RequestBody() {
                @Override public boolean isOneShot() { return true; }
                @Override public MediaType contentType() { return data.contentType(); }
                @Override public long contentLength() throws IOException { return data.contentLength(); }
                @Override public void writeTo(okio.BufferedSink sink) throws IOException { data.writeTo(sink); }
            };
            var request = new Request.Builder().url(endpoint.toString())
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Accept", streaming ? "text/event-stream" : "application/json")
                    .post(oneShot).build();
            var call = http.newBuilder().readTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
                    .newCall(request);
            var response = call.execute();
            return new Response(response.code(), response.body().byteStream(), () -> {
                call.cancel();
                response.close();
            });
        };
    }

    ModelBudgetProxy(Mode mode, Transport transport) {
        this.mode = mode;
        this.transport = transport;
    }

    boolean chatEnabled() {
        return mode != Mode.DETERMINISTIC;
    }

    boolean retriesAllowed() {
        return mode == Mode.APPLICATION;
    }

    boolean embeddingsEnabled(URI endpoint) {
        if (mode == Mode.APPLICATION) return true;
        if (mode == Mode.REMOTE_EVAL) return false;
        return endpoint != null && "http".equals(endpoint.getScheme())
                && Set.of("127.0.0.1", "ollama").contains(endpoint.getHost())
                && endpoint.getPort() == 11434 && endpoint.getUserInfo() == null;
    }

    <T> T embed(URI endpoint, Supplier<T> request) {
        if (!embeddingsEnabled(endpoint)) throw new IllegalStateException("Evaluation embeddings disabled");
        return request.get();
    }

    Response chat(URI endpoint, String apiKey, Map<String, Object> body, ObjectMapper mapper, int timeoutMs)
            throws IOException {
        if (!chatEnabled()) throw new IllegalStateException("Deterministic run forbids remote chat");
        Map<String, Object> sent = body;
        if (mode == Mode.REMOTE_EVAL) {
            if (!"https".equals(endpoint.getScheme()) || !"api.deepseek.com".equals(endpoint.getHost())
                    || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null
                    || (endpoint.getPort() != -1 && endpoint.getPort() != 443)
                    || !"/v1/chat/completions".equals(endpoint.getPath()) || !MODELS.contains(body.get("model"))) {
                throw new IllegalStateException("Evaluation provider pricing is unavailable");
            }
            if (!CHAT_FIELDS.containsAll(body.keySet()) || !(body.get("max_tokens") instanceof Integer requested)
                    || requested <= 0 || !validOptions(body)) {
                throw new IllegalStateException("Unbounded evaluation request");
            }
            int inputTokens = inputBound(body.get("messages"));
            int outputTokens = Math.min(requested, OUTPUT_LIMIT);
            sent = new LinkedHashMap<>(body);
            sent.put("max_tokens", outputTokens);
            sent.put("thinking", Map.of("type", "disabled"));
            byte[] encoded = mapper.writeValueAsBytes(sent);
            reserve(inputTokens, outputTokens);
            return transport.post(endpoint, apiKey, encoded, timeoutMs, Boolean.TRUE.equals(sent.get("stream")));
        }
        return transport.post(endpoint, apiKey, mapper.writeValueAsBytes(sent), timeoutMs,
                Boolean.TRUE.equals(sent.get("stream")));
    }

    private static boolean validOptions(Map<String, Object> body) {
        Object temperature = body.get("temperature");
        return (temperature == null || temperature instanceof Number number
                && Double.isFinite(number.doubleValue()) && number.doubleValue() >= 0 && number.doubleValue() <= 2)
                && (!body.containsKey("stream") || body.get("stream") instanceof Boolean)
                && (!body.containsKey("stream_options") || Map.of("include_usage", true).equals(body.get("stream_options")))
                && (!body.containsKey("response_format") || Map.of("type", "json_object").equals(body.get("response_format")));
    }

    private static int inputBound(Object value) {
        if (!(value instanceof List<?> messages) || messages.isEmpty() || messages.size() > 2) {
            throw new IllegalStateException("Unbounded evaluation messages");
        }
        // A byte-level tokenizer can emit at most one token per UTF-8 byte of plain text.
        // Reserve 1024 further tokens for the fixed two-message provider template and generation prefix.
        long tokens = 1024;
        for (Object item : messages) {
            if (!(item instanceof Map<?, ?> message) || !message.keySet().equals(Set.of("role", "content"))
                    || !Set.of("system", "user").contains(message.get("role"))
                    || !(message.get("content") instanceof String text) || text.length() > INPUT_LIMIT) {
                throw new IllegalStateException("Unbounded evaluation message");
            }
            tokens += text.getBytes(StandardCharsets.UTF_8).length;
        }
        if (tokens > INPUT_LIMIT) throw new IllegalStateException("Evaluation input limit exceeded");
        return (int) tokens;
    }

    private synchronized void reserve(int inputTokens, int outputTokens) {
        long cost = INPUT_RATE * inputTokens + OUTPUT_RATE * outputTokens;
        if (requests >= REQUEST_LIMIT || cost > COST_LIMIT - reserved) {
            throw new IllegalStateException("Evaluation model budget exhausted");
        }
        requests++;
        reserved += cost;
    }

    synchronized Map<String, Object> usage() {
        return Map.of("mode", mode, "reservedRequests", requests, "reservedUsd",
                java.math.BigDecimal.valueOf(reserved, 7));
    }

    record Response(int statusCode, InputStream body, Closeable cancel) {
        Response(int statusCode, InputStream body) {
            this(statusCode, body, body);
        }
    }

    interface Transport {
        Response post(URI endpoint, String apiKey, byte[] payload, int timeoutMs, boolean streaming) throws IOException;
    }
}
