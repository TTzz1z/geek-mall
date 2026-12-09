package com.geekmall.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.geekmall.common.web.InternalRestClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Component
class EmbeddingClient {
    static final int DIMENSIONS = 1024;
    private final RestClient client;
    private final RestClient indexingClient;
    private final String model;
    private final String apiKey;
    private final URI endpoint;
    private final ModelBudgetProxy proxy;
    private final boolean enabled;
    @Value("${geek.knowledge.embedding-model-digest:}") private String pinnedDigest = "";
    private volatile boolean pinChecked;

    static final String BGE_M3_DIGEST = "7907646426070047a77226ac3e684fbbe8410524f7b4a74d02837e43f2146bab";

    EmbeddingClient(String url, String model, String apiKey, String digest) {
        this(url, model, apiKey, new ModelBudgetProxy(ModelBudgetProxy.Mode.DETERMINISTIC));
        this.pinnedDigest = digest;
    }

    EmbeddingClient(String url, String model, String apiKey) {
        this(url, model, apiKey, new ModelBudgetProxy(ModelBudgetProxy.Mode.APPLICATION));
    }

    @org.springframework.beans.factory.annotation.Autowired
    EmbeddingClient(@Value("${geek.knowledge.embedding-url:}") String url,
                    @Value("${geek.knowledge.embedding-model:BAAI/bge-m3}") String model,
                    @Value("${geek.knowledge.embedding-key:}") String apiKey,
                    ModelBudgetProxy proxy) {
        this.proxy = proxy;
        String baseUrl = url.replaceAll("/+$", "");
        this.endpoint = baseUrl.isBlank() ? null : URI.create(baseUrl);
        this.enabled = endpoint != null && proxy.embeddingsEnabled(endpoint);
        this.client = enabled ? InternalRestClient.create(baseUrl) : null;
        this.indexingClient = enabled ? InternalRestClient.create(baseUrl, Duration.ofSeconds(60)) : null;
        this.model = model;
        this.apiKey = apiKey;
    }

    String model() {
        return model;
    }

    boolean enabled() {
        return enabled;
    }

    List<Double> query(String text) {
        String input = model.toLowerCase(java.util.Locale.ROOT).contains("qwen3")
                ? "Instruct: Given a question, retrieve relevant product or policy documents\nQuery: " + text : text;
        return embed(client, List.of(input)).getFirst();
    }

    List<List<Double>> embed(List<String> inputs) {
        return embed(indexingClient, inputs);
    }

    private List<List<Double>> embed(RestClient client, List<String> inputs) {
        if (!enabled) throw new IllegalStateException("embedding endpoint is not configured");
        if (!pinnedDigest.isBlank() && !pinChecked) verifyPin();
        var request = client.post().uri("/embeddings").body(Map.of("model", model, "input", inputs));
        if (!apiKey.isBlank()) request.headers(headers -> headers.setBearerAuth(apiKey));
        JsonNode body = proxy.embed(endpoint, () -> request.retrieve().body(JsonNode.class));
        if (body == null || body.path("data").size() != inputs.size()) throw new IllegalStateException("incomplete embedding response");
        List<List<Double>> result = new ArrayList<>(Collections.nCopies(inputs.size(), null));
        for (JsonNode item : body.path("data")) {
            int index = item.path("index").asInt(-1);
            JsonNode vector = item.path("embedding");
            if (index < 0 || index >= inputs.size() || result.get(index) != null || vector.size() != DIMENSIONS) {
                throw new IllegalStateException("invalid embedding shape");
            }
            var values = new ArrayList<Double>(DIMENSIONS);
            boolean nonzero = false;
            for (JsonNode value : vector) {
                double number = value.asDouble(Double.NaN);
                if (!value.isNumber() || !Double.isFinite(number) || Math.abs(number) > Float.MAX_VALUE) {
                    throw new IllegalStateException("invalid embedding value");
                }
                nonzero |= (float) number != 0;
                values.add(number);
            }
            if (!nonzero) throw new IllegalStateException("empty embedding");
            result.set(index, List.copyOf(values));
        }
        return result;
    }

    synchronized JsonNode verifyPin() {
        if (!enabled || pinnedDigest.isBlank()) throw new IllegalStateException("A pinned local embedding model is required");
        var tags = ollama("/api/tags").path("models");
        for (JsonNode tag : tags) {
            if ((model + ":latest").equals(tag.path("name").asText())
                    && pinnedDigest.equals(tag.path("digest").asText())
                    && "F16".equals(tag.path("details").path("quantization_level").asText())) {
                pinChecked = true;
                return tag;
            }
        }
        pinChecked = false;
        throw new IllegalStateException("Ollama model digest or quantization mismatch");
    }

    JsonNode ollama(String path) {
        if (!enabled || !proxy.embeddingsEnabled(endpoint)) throw new IllegalStateException("Embedding endpoint is disabled");
        var root = InternalRestClient.create(endpoint.resolve("/").toString());
        return proxy.embed(endpoint, () -> root.get().uri(path).retrieve().body(JsonNode.class));
    }
}
