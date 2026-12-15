package com.example.policychat;

import com.knuddels.jtokkit.api.EncodingType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.math.BigDecimal;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("ai")
record AiSettings(
        @NotNull Mode mode, @NotNull Provider provider, @NotBlank String model,
        @NotNull EncodingType encoding, String apiKey,
        @Min(1) @Max(4000) int maxMessageCharacters,
        @Min(128) @Max(100000) int maxInputTokens,
        @Min(4) @Max(10000) int maxOutputTokens,
        @Min(1) int maxContextChunks, @Min(1) int maxContextTokens,
        @Min(0) int maxHistoryTokens, @Min(0) @Max(40) int historyTurns,
        @Min(1) int topK, @DecimalMin("0.01") @DecimalMax("1.0") double minimumScore,
        @Min(1) int baselineTopK, @Min(1) @Max(40) int baselineHistoryTurns,
        @Valid @NotNull Pricing pricing, @Valid @NotNull Budget budget,
        @Min(1) int requestsPerMinute) {

    enum Mode { BASELINE, OPTIMIZED }
    enum Provider { LOCAL, OPENAI }

    record Pricing(@Pattern(regexp = "[A-Z]{3}") @NotNull String currency,
                   @DecimalMin("0") @NotNull BigDecimal inputCostPer1kTokens,
                   @DecimalMin("0") @NotNull BigDecimal outputCostPer1kTokens) {
        BigDecimal cost(long input, long output) {
            return inputCostPer1kTokens.multiply(BigDecimal.valueOf(input))
                    .add(outputCostPer1kTokens.multiply(BigDecimal.valueOf(output)))
                    .movePointLeft(3);
        }
    }

    record Budget(@Min(1) long maxDailyTokensPerUser,
                  @DecimalMin(value = "0", inclusive = false) @NotNull BigDecimal maxDailyCostPerUser) {}
}
