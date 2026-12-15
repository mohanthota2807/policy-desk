package com.example.policychat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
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
        verify(model).select(any(), eq(32));
    }

    private static AiSettings settings(String cost, long tokens, int maxInput, int chunks, int turns, int contextTokens) {
        return new AiSettings(AiSettings.Mode.OPTIMIZED, AiSettings.Provider.LOCAL, "gpt-4o-mini",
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
