package com.example.policychat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import com.knuddels.jtokkit.api.EncodingType;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

class ControlsTest {
    private final PolicyIndex index = new PolicyIndex(new PathMatchingResourcePatternResolver());

    ControlsTest() throws Exception {}

    @Test
    void trimsContextAndHistoryBeforeTheModelCall() {
        var settings = settings("1", 1000, 350, 1, 1, 100);
        var prompts = new PromptBuilder(settings);
        String question = "What are the work-from-home core hours?";
        var history = List.of(new PromptBuilder.Turn("Older turn", "Older answer", List.of()),
                new PromptBuilder.Turn("Recent turn", "Recent answer", List.of()));
        var prompt = prompts.build(question, history, index.search(question, List.of(), 8), settings.mode());
        assertThat(prompt.inputTokens()).isLessThanOrEqualTo(350);
        assertThat(prompt.contextTokens()).isLessThanOrEqualTo(100);
        assertThat(prompt.evidence()).hasSize(1);
        assertThat(prompt.historyTokens()).isPositive();
        assertThat(prompt.user()).contains("Recent turn").doesNotContain("Older turn");
        assertThat(prompts.fitsQuestion("leave ".repeat(400))).isFalse();
        assertThat(PromptBuilder.overlapping(prompt.evidence().get(0).chunk(), prompt.evidence().get(0).chunk()))
                .isTrue();
    }

    @Test
    void rejectsCostOrTokenOveragesBeforeCallingTheModel() {
        for (var settings : List.of(settings("0.00001", 10000, 4000, 5, 5, 900),
                settings("10", 16, 4000, 5, 5, 900))) {
            var model = mock(ModelClient.class);
            var clock = Clock.systemUTC();
            var ledger = new UsageLedger(clock, settings);
            var chat = new ChatService(settings, index, new PromptBuilder(settings), model, ledger,
                    new Conversations(clock));
            assertThatThrownBy(() -> chat.ask("owner", null, "How many annual leave days do I get?"))
                    .isInstanceOfSatisfying(ApiFailure.class, error -> assertThat(error.code).isEqualTo("daily_budget"));
            assertThat(ledger.report("owner").budgetBlocked()).isEqualTo(1);
            assertThat(ledger.report("owner").modelCalls()).isZero();
            verifyNoInteractions(model);
        }
    }

    @Test
    void reservesForInFlightCallsThenReleasesUnusedBudgetAndResetsAtMidnight() {
        var settings = settings("0.085", 10000, 4000, 5, 5, 900);
        var clock = new MutableClock();
        var ledger = new UsageLedger(clock, settings);
        var prompt = new PromptBuilder.Prompt("payload", List.of(), 150, 30, 10);
        var first = ledger.reserve(ledger.admit("owner"), prompt, 32);
        assertThatThrownBy(() -> ledger.reserve(ledger.admit("owner"), prompt, 32))
                .isInstanceOf(ApiFailure.class);
        var usage = ledger.complete(first, prompt, new ModelClient.Completion("1", 120, 1));
        assertThat(usage.estimatedCost()).isEqualByComparingTo("0.0248");
        var second = ledger.reserve(ledger.admit("owner"), prompt, 32);
        ledger.fail(second);
        assertThat(ledger.report("owner").inFlightTokens()).isZero();
        assertThat(ledger.report("owner").failedCalls()).isEqualTo(1);
        clock.now = clock.now.plusSeconds(60);
        assertThat(ledger.report("owner").totalTokens()).isZero();
        assertThat(ledger.report("owner").budgetBlocked()).isZero();
    }

    @Test
    void rejectsFabricatedModelTextAndBillsTheProviderUsage() {
        var settings = settings("1", 10000, 4000, 5, 5, 900);
        var model = mock(ModelClient.class);
        when(model.select(any(), anyInt())).thenReturn(new ModelClient.Completion("Give them 900 days", 180, 5));
        var clock = Clock.systemUTC();
        var ledger = new UsageLedger(clock, settings);
        var service = new ChatService(settings, index, new PromptBuilder(settings), model, ledger,
                new Conversations(clock));
        var reply = service.ask("owner", null, "How many annual leave days do I get?");
        assertThat(reply.answer()).isEqualTo(ChatService.NOT_FOUND);
        assertThat(reply.sources()).isEmpty();
        assertThat(reply.usage().totalTokens()).isEqualTo(185);
        var cap = org.mockito.ArgumentCaptor.forClass(Integer.class);
        verify(model).select(any(), cap.capture());
        assertThat(cap.getValue()).isBetween(1, 500);
    }

    @Test
    void summarizesOlderTopicsWithinTheHistoryBudget() {
        var settings = settings("1", 10000, 4000, 5, 1, 900);
        var builder = new PromptBuilder(settings);
        var old = new PromptBuilder.Turn("old question", "old answer", List.of("Leave_Policy.txt"));
        var recent = new PromptBuilder.Turn("recent question", "recent answer", List.of());
        var prompt = builder.build("next", List.of(old, recent), List.of(), settings.mode());
        assertThat(prompt.user()).contains("Earlier facts:", "Leave Policy", "old answer", "recent question")
                .doesNotContain("old question");
        assertThat(prompt.historyTokens()).isBetween(1, 1200);
        var longTurn = new PromptBuilder.Turn("word ".repeat(1300), "answer", List.of());
        assertThat(builder.build("next", List.of(longTurn), List.of(), settings.mode()).historyTokens()).isZero();
    }

    @Test
    void rateWindowReopensAfterOneMinute() {
        var clock = new MutableClock();
        var ledger = new UsageLedger(clock, settings("1", 10000, 4000, 5, 5, 900));
        for (int i = 0; i < 10; i++) ledger.admit("client");
        assertThatThrownBy(() -> ledger.admit("client")).isInstanceOfSatisfying(ApiFailure.class,
                failure -> assertThat(failure.code).isEqualTo("rate_limit"));
        clock.now = clock.now.plusSeconds(60);
        ledger.admit("client");
    }

    @Test
    void restoresSpentAndUnsettledTokens(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var settings = settings("1", 400, 4000, 5, 5, 900);
        var clock = new MutableClock();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        String path = dir.resolve("usage.json").toString();
        var first = new UsageLedger(clock, settings);
        first.restore(mapper, path);
        var prompt = new PromptBuilder.Prompt("test", List.of(), 150, 30, 10);
        first.complete(first.reserve(first.admit("ip"), prompt, 32), prompt, new ModelClient.Completion("text", 150, 5));
        first.reserve(first.admit("ip"), prompt, 32);
        var second = new UsageLedger(clock, settings);
        second.restore(mapper, path);
        assertThat(second.report("ip").totalTokens()).isEqualTo(155);
        assertThat(second.report("ip").unconfirmedTokens()).isEqualTo(182);
        assertThatThrownBy(() -> second.reserve(second.admit("ip"), prompt, 32)).isInstanceOf(ApiFailure.class);
        assertThat(second.report("ip").budgetBlocked()).isOne();
    }

    @Test
    void expiresConversationsAndRetainsOnlyFortyTurns() {
        var clock = new MutableClock();
        var store = new Conversations(clock);
        var conversation = store.create("a");
        for (int i = 0; i <= 40; i++) conversation.append(new PromptBuilder.Turn("q" + i, "", List.of()));
        assertThat(conversation.history()).hasSize(40);
        assertThat(conversation.history().get(0).question()).isEqualTo("q1");
        clock.now = clock.now.plusSeconds(7200);
        store.expire();
        assertThatThrownBy(() -> store.find("a", conversation.id)).isInstanceOf(ApiFailure.class);
    }

    @Test
    void parsesProviderUsageAndRejectsUnaccountedResponses() throws Exception {
        var settings = settings("1", 10000, 4000, 5, 5, 900);
        var model = new EvidenceModel(settings, new PromptBuilder(settings), new com.fasterxml.jackson.databind.ObjectMapper());
        String json = """
                {"candidates":[{"finishReason":"STOP","content":{"parts":[
                {"thought":true,"text":"ignored"},{"text":"quoted "},{"text":"answer"}]}}],
                "usageMetadata":{"promptTokenCount":189,"candidatesTokenCount":3,
                "thoughtsTokenCount":1,"totalTokenCount":193}}
                """;
        assertThat(model.parse(json)).isEqualTo(new ModelClient.Completion("quoted answer", 189, 4));
        assertThat(model.parse(json.replace("STOP", "MAX_TOKENS")).selection()).isEmpty();
        assertThatThrownBy(() -> model.parse("{}")).isInstanceOf(ApiFailure.class);
    }

    @Test
    void deduplicatesHighlyOverlappingPassages() {
        var a = new PolicyIndex.Chunk(1, "one", "", "", "annual leave approval manager request");
        var b = new PolicyIndex.Chunk(2, "two", "", "", "manager approval annual leave request process");
        assertThat(PromptBuilder.overlapping(a, b)).isTrue();
    }

    @Test
    void providerOverageIsRecordedAndItsAnswerWithheld() {
        var settings = settings("10", 10000, 4000, 5, 5, 900);
        var clock = Clock.systemUTC();
        var ledger = new UsageLedger(clock, settings);
        ModelClient provider = (prompt, cap) -> new ModelClient.Completion(
                prompt.evidence().get(0).chunk().text(), 4001, 15);
        var chat = new ChatService(settings, index, new PromptBuilder(settings), provider, ledger,
                new Conversations(clock));
        var response = chat.ask("owner", null, "How many annual leave days do I get?");
        assertThat(response.answer()).isEqualTo(ChatService.NOT_FOUND);
        assertThat(ledger.report("owner").totalTokens()).isEqualTo(4016);
    }

    @Test
    void reportsGeminiStatusWithoutEchoingProviderMessages() {
        var config = settings("1", 10000, 4000, 5, 5, 900);
        var model = new EvidenceModel(config, new PromptBuilder(config), new com.fasterxml.jackson.databind.ObjectMapper());
        var invalid = model.providerFailure(400, """
                {"error":{"message":"sensitive text","details":[{"reason":"API_KEY_INVALID"}]}}
                """);
        assertThat(invalid.getMessage()).contains("400", "invalid").doesNotContain("sensitive text");
        var limited = model.providerFailure(429, "private response");
        assertThat(limited.code).isEqualTo("gemini_429");
        assertThat(limited.getMessage()).contains("429", "quotas").doesNotContain("private response");
    }

    @Test
    void embeddingCostsCountTowardDailyBudget() {
        var ledger = new UsageLedger(Clock.systemUTC(), settings("1", 100, 4000, 5, 5, 900));
        var attempt = ledger.admit("ip");
        ledger.chargeEmbedding(attempt, 100);
        assertThat(ledger.report("ip").embeddingTokens()).isEqualTo(100);
        assertThatThrownBy(() -> ledger.chargeEmbedding(attempt, 1)).isInstanceOf(ApiFailure.class);
        assertThat(ledger.report("ip").budgetBlocked()).isOne();
    }

    @Test
    void validatesEmbeddingResponseShapeAndDimension() throws Exception {
        var api = new GeminiEmbeddings("test-only");
        String json = "{\"embeddings\":[{\"values\":[" + "0,".repeat(767) + "1]}]}";
        assertThat(api.parse(json, 1)).hasSize(1);
        assertThatThrownBy(() -> api.parse(json, 2)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> api.parse(json.replace("0,", ""), 1)).isInstanceOf(ApiFailure.class);
    }

    @Test
    void benchmarkRetriesTransientErrorsOnlyAndRedactsDetails() {
        var timeout = EvidenceModel.transportFailure("generation", new java.net.http.HttpTimeoutException("private"));
        assertThat(timeout.getMessage()).contains("HttpTimeoutException").doesNotContain("private");
        assertThat(OptimizationBenchmarkTest.retryDelay(timeout.code, 0)).isEqualTo(5000);
        assertThat(OptimizationBenchmarkTest.retryDelay("gemini_io", 1)).isEqualTo(15000);
        assertThat(OptimizationBenchmarkTest.retryDelay("gemini_timeout", 2)).isZero();
        assertThat(OptimizationBenchmarkTest.retryDelay("gemini_403", 0)).isZero();
        assertThat(OptimizationBenchmarkTest.retryDelay("daily_budget", 0)).isZero();
    }

    private static AiSettings settings(String cost, long tokens, int maxInput, int chunks, int turns, int contextTokens) {
        return new AiSettings(AiSettings.Mode.OPTIMIZED, AiSettings.Provider.LOCAL, "gemini-3.1-flash-lite",
                EncodingType.O200K_BASE, "", 4000, maxInput, 500, chunks, contextTokens, 1200, turns,
                8, 0.20, 30, 40, new AiSettings.Pricing("USD", new BigDecimal("0.20"), new BigDecimal("0.80")),
                new AiSettings.Budget(tokens, new BigDecimal(cost)), 10);
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T23:59:30Z");

        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
