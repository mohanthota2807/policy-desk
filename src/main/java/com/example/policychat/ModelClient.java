package com.example.policychat;

interface ModelClient {
    record Completion(String selection, int inputTokens, int outputTokens) {}
    Completion select(PromptBuilder.Prompt prompt, int maxOutputTokens);
}
