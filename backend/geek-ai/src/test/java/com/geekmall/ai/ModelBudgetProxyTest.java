package com.geekmall.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ModelBudgetProxyTest {
    private static final URI ENDPOINT = URI.create("https://api.deepseek.com/v1/chat/completions");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void eightConcurrentFailedRequestsRetainReservationsAndNinthHasZeroEgress() throws Exception {
        var egress = new AtomicInteger();
        var budget = new ModelBudgetProxy(ModelBudgetProxy.Mode.REMOTE_EVAL, (url, key, body, timeout, stream) -> {
            egress.incrementAndGet();
            assertThat(JSON.readTree(body).path("max_tokens").asInt()).isEqualTo(512);
            throw new IOException("usage unknown");
        });
        Callable<Void> dispatch = () -> {
            assertThatThrownBy(() -> budget.chat(ENDPOINT, "fixture", chat("hello"), JSON, 1000))
                    .isInstanceOf(IOException.class);
            return null;
        };
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var result : tasks.invokeAll(java.util.Collections.nCopies(8, dispatch))) result.get();
        }
        assertThatThrownBy(() -> budget.chat(ENDPOINT, "fixture", chat("hello"), JSON, 1000))
                .hasMessageContaining("budget exhausted");
        assertThat(egress.get()).isEqualTo(8);
        assertThat(budget.usage()).containsEntry("reservedRequests", 8);
    }

    @Test
    void costLimitRejectsBeforeEgress() throws Exception {
        var egress = new AtomicInteger();
        var budget = new ModelBudgetProxy(ModelBudgetProxy.Mode.REMOTE_EVAL, (url, key, body, timeout, stream) -> {
            egress.incrementAndGet();
            return new ModelBudgetProxy.Response(503, java.io.InputStream.nullInputStream());
        });
        var request = chat("a".repeat(31_000));
        for (int i = 0; i < 4; i++) budget.chat(ENDPOINT, "fixture", request, JSON, 1000);
        assertThatThrownBy(() -> budget.chat(ENDPOINT, "fixture", request, JSON, 1000))
                .hasMessageContaining("budget exhausted");
        assertThat(egress.get()).isEqualTo(4);
        assertThat(budget.usage()).containsEntry("reservedRequests", 4);
    }

    @Test
    void deterministicUnknownProviderUnboundedInputAndRemoteEmbeddingsHaveZeroEgress() {
        ModelBudgetProxy.Transport fail = (url, key, body, timeout, stream) -> {
            throw new AssertionError("Provider received an unauthorized request");
        };
        var deterministic = new ModelBudgetProxy(ModelBudgetProxy.Mode.DETERMINISTIC, fail);
        var remote = new ModelBudgetProxy(ModelBudgetProxy.Mode.REMOTE_EVAL, fail);
        assertThatThrownBy(() -> deterministic.chat(ENDPOINT, "fixture", chat(""), JSON, 1000))
                .hasMessageContaining("forbids remote chat");
        assertThatThrownBy(() -> remote.chat(URI.create("https://example.invalid"), "fixture", chat(""), JSON, 1000))
                .hasMessageContaining("pricing");
        assertThatThrownBy(() -> remote.chat(ENDPOINT, "fixture", chat("😺".repeat(10_000)), JSON, 1000))
                .hasMessageContaining("input limit");
        assertThatThrownBy(() -> remote.embed(URI.create("http://ollama:11434/v1"), () -> {
            throw new AssertionError("Embedding provider was called");
        })).hasMessageContaining("disabled");
        assertThat(remote.usage()).containsEntry("reservedRequests", 0);
    }

    private static Map<String, Object> chat(String prompt) {
        return Map.of("model", "deepseek-flash", "messages", List.of(Map.of("role", "user", "content", prompt)),
                "max_tokens", 2048);
    }
}
