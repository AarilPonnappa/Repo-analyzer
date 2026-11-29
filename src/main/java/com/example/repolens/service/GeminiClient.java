package com.example.repolens.service;

import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Small client for the Gemini REST API: text generation and embeddings.
 *
 * Gemini only ever sees facts that Java already computed (or code excerpts from the repo),
 * and everything it writes is checked afterwards by FactChecker.
 * If GEMINI_API_KEY isn't set, enabled() is false and callers use their non-AI fallback.
 */
@Service
public class GeminiClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiClient.class);

    public static final int EMBEDDING_DIMENSIONS = 768;
    private static final int EMBED_BATCH_SIZE = 100;     // the API's limit per batch request
    private static final int MAX_ATTEMPTS = 4;

    private final RestClient restClient;
    private final String apiKey;
    private final String model;
    private final String embeddingModel;

    public GeminiClient(@Value("${gemini.api.key:}") String apiKey,
                        @Value("${gemini.model:gemini-3.5-flash-lite}") String model,
                        @Value("${gemini.embedding-model:gemini-embedding-001}") String embeddingModel,
                        @Value("${gemini.base-url:https://generativelanguage.googleapis.com}") String baseUrl) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(10));
        factory.setReadTimeout(Duration.ofSeconds(90));
        this.restClient = RestClient.builder()
                .baseUrl(baseUrl)
                // Buffered, so requests are sent with a Content-Length instead of chunked
                .requestFactory(new BufferingClientHttpRequestFactory(factory))
                .build();
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        this.model = model;
        this.embeddingModel = embeddingModel;
    }

    public boolean enabled() {
        return !apiKey.isEmpty();
    }

    public String model() {
        return model;
    }

    // ---------------------------------------------------------------- text generation

    /**
     * Sends one prompt and returns the model's text.
     *
     * @param system instructions that apply to the whole answer
     * @param prompt the facts and the question
     * @param json   true to ask for a JSON answer
     */
    public String generate(String system, String prompt, boolean json) {
        requireEnabled();
        Map<String, Object> generationConfig = new LinkedHashMap<>();
        generationConfig.put("temperature", 0.2);
        if (json) {
            generationConfig.put("responseMimeType", "application/json");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("systemInstruction", Map.of("parts", List.of(Map.of("text", system))));
        body.put("contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", prompt)))));
        body.put("generationConfig", generationConfig);

        GenerateResponse response = post("/v1beta/models/" + model + ":generateContent", body, GenerateResponse.class);
        if (response == null || response.candidates() == null || response.candidates().isEmpty()) {
            throw new GeminiException("Gemini returned no answer.");
        }
        Candidate candidate = response.candidates().get(0);
        StringBuilder text = new StringBuilder();
        if (candidate.content() != null && candidate.content().parts() != null) {
            for (Part part : candidate.content().parts()) {
                if (part.text() != null && !Boolean.TRUE.equals(part.thought())) {
                    text.append(part.text());
                }
            }
        }
        if (text.isEmpty()) {
            throw new GeminiException("Gemini returned an empty answer (" + candidate.finishReason() + ").");
        }
        return text.toString().trim();
    }

    // ---------------------------------------------------------------- embeddings

    /** Embeds code chunks for search. Returns one vector per text, in the same order. */
    public List<float[]> embedDocuments(List<String> texts) {
        requireEnabled();
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += EMBED_BATCH_SIZE) {
            List<String> batch = texts.subList(start, Math.min(texts.size(), start + EMBED_BATCH_SIZE));
            List<Map<String, Object>> requests = new ArrayList<>();
            for (String text : batch) {
                requests.add(embedRequest(text, "RETRIEVAL_DOCUMENT"));
            }
            BatchEmbedResponse response = post("/v1beta/models/" + embeddingModel + ":batchEmbedContents",
                    Map.of("requests", requests), BatchEmbedResponse.class);
            if (response == null || response.embeddings() == null || response.embeddings().size() != batch.size()) {
                throw new GeminiException("Gemini returned the wrong number of embeddings.");
            }
            for (Embedding e : response.embeddings()) {
                vectors.add(normalize(toArray(e.values())));
            }
        }
        return vectors;
    }

    /** Embeds a user's question. */
    public float[] embedQuery(String text) {
        requireEnabled();
        EmbedResponse response = post("/v1beta/models/" + embeddingModel + ":embedContent",
                embedRequest(text, "RETRIEVAL_QUERY"), EmbedResponse.class);
        if (response == null || response.embedding() == null) {
            throw new GeminiException("Gemini returned no embedding.");
        }
        return normalize(toArray(response.embedding().values()));
    }

    private Map<String, Object> embedRequest(String text, String taskType) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("model", "models/" + embeddingModel);
        request.put("content", Map.of("parts", List.of(Map.of("text", text))));
        request.put("embedContentConfig", Map.of("taskType", taskType, "outputDimensionality", EMBEDDING_DIMENSIONS));
        return request;
    }

    // Vectors are stored as bytes in the database: 4 bytes per float
    public static byte[] toBytes(float[] vector) {
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * 4);
        for (float v : vector) buffer.putFloat(v);
        return buffer.array();
    }

    public static float[] fromBytes(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        float[] vector = new float[bytes.length / 4];
        for (int i = 0; i < vector.length; i++) vector[i] = buffer.getFloat();
        return vector;
    }

    // Unit length, so cosine similarity is a plain dot product
    private static float[] normalize(float[] v) {
        double sum = 0;
        for (float x : v) sum += x * x;
        double norm = Math.sqrt(sum);
        if (norm == 0) return v;
        for (int i = 0; i < v.length; i++) v[i] = (float) (v[i] / norm);
        return v;
    }

    private static float[] toArray(List<Double> values) {
        if (values == null) throw new GeminiException("Gemini returned an empty embedding.");
        float[] v = new float[values.size()];
        for (int i = 0; i < v.length; i++) v[i] = values.get(i).floatValue();
        return v;
    }

    // ---------------------------------------------------------------- HTTP with retries

    private <T> T post(String path, Object body, Class<T> type) {
        long waitMs = 1000;
        for (int attempt = 1; ; attempt++) {
            try {
                return restClient.post()
                        .uri(path)
                        .header("x-goog-api-key", apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(body)
                        .retrieve()
                        .body(type);
            } catch (RestClientResponseException e) {
                int status = e.getStatusCode().value();
                boolean retryable = status == 429 || status >= 500;
                if (!retryable || attempt >= MAX_ATTEMPTS) {
                    throw new GeminiException("Gemini request failed with HTTP " + status + ".", e);
                }
                log.info("Gemini answered {}; retrying in {} ms", status, waitMs);
            } catch (RestClientException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw new GeminiException("Couldn't reach Gemini.", e);
                }
            }
            sleep(waitMs);
            waitMs *= 2;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GeminiException("Interrupted while waiting for Gemini.");
        }
    }

    private void requireEnabled() {
        if (!enabled()) {
            throw new GeminiException("GEMINI_API_KEY is not set.");
        }
    }

    public static class GeminiException extends RuntimeException {
        public GeminiException(String message) { super(message); }
        public GeminiException(String message, Throwable cause) { super(message, cause); }
    }

    // ---------------------------------------------------------------- response shapes

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record GenerateResponse(List<Candidate> candidates) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Candidate(Content content, String finishReason) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Content(List<Part> parts) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Part(String text, Boolean thought) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EmbedResponse(Embedding embedding) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record BatchEmbedResponse(List<Embedding> embeddings) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Embedding(List<Double> values) {}
}
