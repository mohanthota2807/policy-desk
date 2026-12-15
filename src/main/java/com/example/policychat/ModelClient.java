package com.example.policychat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

interface ModelClient {
    record Completion(String selection, int inputTokens, int outputTokens) {}
    Completion select(PromptBuilder.Prompt prompt, int maxOutputTokens);
}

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
        if (settings.provider() == AiSettings.Provider.OPENAI) {
            if (settings.apiKey() == null || settings.apiKey().isBlank()) {
                throw new IllegalStateException("Set OPENAI_API_KEY for the OpenAI provider");
            }
            if (settings.pricing().inputCostPer1kTokens().signum() <= 0
                    || settings.pricing().outputCostPer1kTokens().signum() <= 0) {
                throw new IllegalStateException("Set positive input and output prices for the OpenAI provider");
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
                    .findFirst().map(hit -> Integer.toString(hit.chunk().id())).orElse("NONE");
            if (prompts.tokens(selection) > maxOutputTokens) {
                return new Completion("", prompt.inputTokens(), 0);
            }
            return new Completion(selection, prompt.inputTokens(), prompts.tokens(selection));
        }
        return openAi(prompt, maxOutputTokens);
    }

    private Completion openAi(PromptBuilder.Prompt prompt, int maxOutputTokens) {
        try {
            var messages = List.of(Map.of("role", "system", "content", PromptBuilder.INSTRUCTIONS),
                    Map.of("role", "user", "content", prompt.user()));
            var body = Map.of("model", settings.model(), "messages", messages,
                    "max_completion_tokens", maxOutputTokens, "store", false);
            var request = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/chat/completions"))
                    .timeout(Duration.ofSeconds(35))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + settings.apiKey())
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw ApiFailure.modelUnavailable();
            }
            JsonNode result = json.readTree(response.body());
            JsonNode choice = result.path("choices").path(0);
            JsonNode usage = result.path("usage");
            int input = usage.path("prompt_tokens").asInt(-1);
            int output = usage.path("completion_tokens").asInt(-1);
            if (input < 1 || output < 0) {
                throw ApiFailure.modelUnavailable();
            }
            String selection = "stop".equals(choice.path("finish_reason").asText())
                    ? choice.path("message").path("content").asText("") : "";
            return new Completion(selection, input, output);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw ApiFailure.modelUnavailable();
        } catch (IOException error) {
            throw ApiFailure.modelUnavailable();
        }
    }
}
