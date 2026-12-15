package com.example.policychat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

final class GeminiEmbeddings {
    static final int DIMENSIONS = 768;
    static final String MODEL = "gemini-embedding-2";
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private final String key;

    GeminiEmbeddings(String key) {
        if (key == null || key.isBlank()) throw new IllegalStateException("Set GEMINI_API_KEY");
        this.key = key;
    }

    List<String> embed(List<String> inputs) {
        var requests = inputs.stream().map(text -> Map.of(
                "model", "models/" + MODEL, "outputDimensionality", DIMENSIONS,
                "content", Map.of("parts", List.of(Map.of("text", text))))).toList();
        try {
            var request = HttpRequest.newBuilder(URI.create("https://generativelanguage.googleapis.com/v1beta/models/"
                    + MODEL + ":batchEmbedContents")).timeout(Duration.ofSeconds(45))
                    .header("Content-Type", "application/json").header("x-goog-api-key", key)
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of("requests", requests))))
                    .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new ApiFailure(HttpStatus.BAD_GATEWAY,
                        "gemini_" + response.statusCode(), "Gemini HTTP " + response.statusCode() + " during embedding");
            }
            return parse(response.body(), inputs.size());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ApiFailure.modelUnavailable();
        } catch (java.io.IOException e) {
            throw EvidenceModel.transportFailure("embedding", e);
        }
    }

    List<String> parse(String body, int expected) throws java.io.IOException {
        var rows = json.readTree(body).path("embeddings");
        if (!rows.isArray() || rows.size() != expected) throw ApiFailure.modelUnavailable();
        var result = new ArrayList<String>();
        for (var row : rows) {
            var values = row.path("values");
            if (!values.isArray() || values.size() != DIMENSIONS) throw ApiFailure.modelUnavailable();
            double norm = 0;
            for (var value : values) {
                if (!value.isNumber()) throw ApiFailure.modelUnavailable();
                norm += value.asDouble() * value.asDouble();
            }
            if (!Double.isFinite(norm) || norm == 0) throw ApiFailure.modelUnavailable();
            result.add(values.toString());
        }
        return result;
    }
}
