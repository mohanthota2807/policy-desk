package com.example.policychat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
final class EvidenceModel implements ModelClient {
    private final AiSettings settings;
    private final PromptBuilder prompts;
    private final ObjectMapper json;
    private final HttpClient http;

    EvidenceModel(AiSettings settings, PromptBuilder prompts, ObjectMapper json) {
        this.settings = settings;
        this.prompts = prompts;
        this.json = json;
        if (settings.provider() == AiSettings.Provider.GEMINI) {
            if (settings.apiKey() == null || settings.apiKey().isBlank()) {
                throw new IllegalStateException("Set GEMINI_API_KEY for the Gemini provider");
            }
            if (settings.pricing().inputCostPer1kTokens().signum() <= 0
                    || settings.pricing().outputCostPer1kTokens().signum() <= 0) {
                throw new IllegalStateException("Set positive input and output prices for the Gemini provider");
            }
            http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
        } else {
            http = null;
        }
    }

    @Override
    public Completion select(PromptBuilder.Prompt prompt, int maxOutputTokens) {
        if (settings.provider() == AiSettings.Provider.LOCAL) {
            String selection = prompt.evidence().stream()
                    .filter(hit -> hit.score() >= settings.minimumScore())
                    .findFirst().map(hit -> hit.chunk().text()).orElse("NONE");
            if (prompts.tokens(selection) > maxOutputTokens) {
                return new Completion("", prompt.inputTokens(), 0);
            }
            return new Completion(selection, prompt.inputTokens(), prompts.tokens(selection));
        }
        return gemini(prompt, maxOutputTokens);
    }

    private Map<String, Object> content(PromptBuilder.Prompt prompt) {
        var body = new HashMap<String, Object>();
        body.put("systemInstruction", Map.of("parts", List.of(Map.of("text", PromptBuilder.INSTRUCTIONS))));
        body.put("contents", List.of(Map.of("role", "user", "parts", List.of(Map.of("text", prompt.user())))));
        return body;
    }

    PromptBuilder.Prompt measured(PromptBuilder.Prompt prompt) {
        var body = content(prompt);
        body.put("model", "models/" + settings.model());
        String response = post("countTokens", Map.of("generateContentRequest", body), 20);
        try {
            int actual = json.readTree(response).path("totalTokens").asInt(-1);
            if (actual <= 0) throw ApiFailure.modelUnavailable();
            if (actual > settings.maxInputTokens()) {
                throw new ApiFailure(HttpStatus.BAD_REQUEST,
                        "input_limit", "Gemini input exceeds the token limit. Shorten the question.");
            }
            return new PromptBuilder.Prompt(prompt.user(), prompt.evidence(), actual,
                    prompt.contextTokens(), prompt.historyTokens());
        } catch (IOException error) {
            throw transportFailure("token counting", error);
        }
    }

    private Completion gemini(PromptBuilder.Prompt prompt, int maxOutputTokens) {
        var body = content(prompt);
        body.put("generationConfig", Map.of("maxOutputTokens", maxOutputTokens,
                "thinkingConfig", Map.of("thinkingLevel", "minimal")));
        try {
            return parse(post("generateContent", body, 100));
        } catch (IOException error) {
            throw transportFailure("generation", error);
        }
    }

    private String post(String operation, Map<String, Object> body, int timeoutSeconds) {
        if (!settings.model().matches("[a-zA-Z0-9._-]+")) throw ApiFailure.modelUnavailable();
        var endpoint = URI.create("https://generativelanguage.googleapis.com/v1beta/models/"
                + settings.model() + ":" + operation);
        try {
            var request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(timeoutSeconds))
                    .header("Content-Type", "application/json")
                    .header("x-goog-api-key", settings.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw providerFailure(response.statusCode(), response.body());
            return response.body();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw ApiFailure.modelUnavailable();
        } catch (IOException error) {
            throw transportFailure(operation, error);
        }
    }

    static ApiFailure transportFailure(String stage, IOException error) {
        String reason = error instanceof java.net.http.HttpTimeoutException ? "timeout"
                : error instanceof com.fasterxml.jackson.core.JsonProcessingException ? "response"
                : error instanceof javax.net.ssl.SSLException ? "tls" : "io";
        return new ApiFailure(HttpStatus.BAD_GATEWAY, "gemini_" + reason,
                "Gemini " + stage + " failed (" + error.getClass().getSimpleName() + ").");
    }

    ApiFailure providerFailure(int status, String body) {
        String advice = switch (status) {
            case 400 -> "Check the request parameters and selected model.";
            case 401, 403 -> "Check the Gemini key and project permissions.";
            case 404 -> "Check model availability for this API version.";
            case 429 -> "Check the project rate and daily quotas in Google AI Studio.";
            case 500, 502, 503, 504 -> "Gemini is temporarily unavailable.";
            default -> "Check the Gemini API configuration.";
        };
        // Never forward raw provider messages, which may contain credentials or prompt text.
        try {
            for (var detail : json.readTree(body).path("error").path("details")) {
                advice = switch (detail.path("reason").asText()) {
                    case "API_KEY_INVALID", "API_KEY_EXPIRED" -> "Replace the invalid or expired Gemini key.";
                    case "SERVICE_DISABLED" -> "Enable the Generative Language API for this project.";
                    default -> advice;
                };
            }
        } catch (IOException ignored) {
            // The HTTP status remains useful for non-JSON responses.
        }
        return new ApiFailure(HttpStatus.BAD_GATEWAY,
                "gemini_" + status, "Gemini HTTP " + status + ". " + advice);
    }

    Completion parse(String body) throws IOException {
        JsonNode result = json.readTree(body);
        JsonNode choice = result.path("candidates").path(0);
        JsonNode usage = result.path("usageMetadata");
        int input = usage.path("promptTokenCount").asInt(-1);
        int total = usage.path("totalTokenCount").asInt(-1);
        if (input < 1 || total < input) throw ApiFailure.modelUnavailable();
        var answer = new StringBuilder();
        if ("STOP".equals(choice.path("finishReason").asText())) {
            for (var part : choice.path("content").path("parts")) {
                if (!part.path("thought").asBoolean()) answer.append(part.path("text").asText(""));
            }
        }
        return new Completion(answer.toString(), input, total - input);
    }
}
