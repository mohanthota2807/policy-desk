package com.example.policychat;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "ai.provider=${benchmark.provider:local}",
        "ai.requests-per-minute=100", "ai.budget.max-daily-tokens-per-user=1000000",
        "ai.budget.max-daily-cost-per-user=100",
        "ai.pricing.input-cost-per-1k-tokens=${AI_INPUT_PRICE:0.20}",
        "ai.pricing.output-cost-per-1k-tokens=${AI_OUTPUT_PRICE:0.80}"})
class OptimizationBenchmarkTest {
    private static final String LEAVE = "Leave_Policy.txt";
    private static final String REMOTE = "Work_From_Home_Policy.txt";
    private static final String TRAVEL = "Travel_Policy.txt";
    private static final String IT = "IT_Support_Policy.txt";
    private static final String BENEFITS = "Employee_Benefits.txt";
    private static final String EXPENSE = "Expense_Policy.txt";
    private static final String SECURITY = "Security_Awareness_Policy.txt";

    private static final List<Expected> EXPECTED = List.of(
            new Expected(LEAVE, "24 working days"), new Expected(LEAVE, "Up to 5"),
            new Expected(LEAVE, "12 working days"), new Expected(REMOTE, "up to 2 working days"),
            new Expected(REMOTE, "10:00 AM to 5:00 PM"), new Expected(TRAVEL, "INR 6,000"),
            new Expected(TRAVEL, "INR 1,200"), new Expected(TRAVEL, "10 calendar days"),
            new Expected(IT, "within 1 business day"), new Expected(IT, "emergency IT support channel"),
            new Expected(IT, "will never"), new Expected(BENEFITS, "Eligible full-time employees"),
            new Expected(BENEFITS, "approved learning programs"), new Expected(EXPENSE, "10 calendar days"),
            new Expected(EXPENSE, "generally not reimbursable"), new Expected(SECURITY, "reported immediately"),
            new Expected(SECURITY, "service and use case have been approved"),
            new Expected(null, null), new Expected(null, null), new Expected(null, null));

    @Autowired ChatService chats;
    @Autowired UsageLedger ledger;
    @Autowired AiSettings settings;

    @Test
    void comparesBothModesWithTheSameQuestions() throws Exception {
        if (settings.provider() == AiSettings.Provider.OPENAI) {
            assertThat(System.getenv("AI_INPUT_PRICE")).as("live input price").isNotBlank();
            assertThat(System.getenv("AI_OUTPUT_PRICE")).as("live output price").isNotBlank();
        }
        var cases = loadCases();
        var baseline = run(AiSettings.Mode.BASELINE, cases);
        var optimized = run(AiSettings.Mode.OPTIMIZED, cases);
        Files.createDirectories(Path.of("target"));
        Files.writeString(Path.of("target/optimization-comparison.md"), report(baseline, optimized, cases));
        if (settings.provider() == AiSettings.Provider.LOCAL) {
            assertThat(baseline.failures()).as("baseline answer/citation failures").isEmpty();
            assertThat(optimized.failures()).as("optimized answer/citation failures").isEmpty();
            assertThat(optimized.usage.totalTokens()).isLessThan(baseline.usage.totalTokens());
            assertThat(optimized.usage.estimatedCost()).isLessThan(baseline.usage.estimatedCost());
        }
    }

    private static List<Case> loadCases() throws Exception {
        List<String> questions;
        try (var stream = new ClassPathResource("RAG_Validation_Questions.txt").getInputStream()) {
            questions = new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(line -> line.matches("\\d+\\. .*"))
                    .map(line -> line.replaceFirst("^\\d+\\. ", "").replace(" (Expected: not found)", ""))
                    .toList();
        }
        assertThat(questions).hasSameSizeAs(EXPECTED);
        var cases = new ArrayList<Case>();
        for (int i = 0; i < questions.size(); i++) {
            cases.add(new Case(questions.get(i), EXPECTED.get(i)));
        }
        cases.add(new Case("How many annual leave days do I get?", new Expected(LEAVE, "24 working days")));
        cases.add(new Case("And how many can I carry forward?", new Expected(LEAVE, "Up to 5")));
        cases.add(new Case("What is the domestic hotel reimbursement limit?", new Expected(TRAVEL, "INR 6,000")));
        cases.add(new Case("What about meals?", new Expected(TRAVEL, "INR 1,200")));
        cases.add(new Case("Can I work from home three days every week?", new Expected(REMOTE, "up to 2 working days")));
        cases.add(new Case("What are its core hours?", new Expected(REMOTE, "10:00 AM to 5:00 PM")));
        return List.copyOf(cases);
    }

    private Run run(AiSettings.Mode mode, List<Case> cases) {
        String owner = "benchmark-" + mode;
        UUID conversation = null;
        var failures = new ArrayList<String>();
        int successfulRefusals = 0;
        for (Case row : cases) {
            var response = chats.ask(owner, conversation, row.question, mode);
            conversation = response.conversationId();
            if (!row.expected.matches(response)) {
                failures.add(row.question + " -> " + response.answer() + " " + response.sources());
            } else if (row.expected.source == null) {
                successfulRefusals++;
            }
        }
        return new Run(ledger.report(owner), successfulRefusals, List.copyOf(failures));
    }

    private String report(Run baseline, Run optimized, List<Case> cases) {
        int count = cases.size();
        long unsupported = cases.stream().filter(row -> row.expected.source == null).count();
        return """
                # Baseline vs. optimized

                Provider mode: %s. Both modes replay the same %d turns in a fresh conversation.
                Prices (%s per 1,000 tokens): %s input and %s output.
                Averages include all chat requests, including refusals that skip the model.

                | Metric | Baseline | Optimized |
                | --- | ---: | ---: |
                | Model calls | %d | %d |
                | Average input tokens | %s | %s |
                | Average context tokens | %s | %s |
                | Average history tokens | %s | %s |
                | Average output tokens | %s | %s |
                | Average total tokens | %s | %s |
                | Estimated cost per request (%s) | %s | %s |
                | Passed answer and citation checks | %d/%d | %d/%d |
                | Correct unsupported refusals | %d/%d | %d/%d |

                Baseline mismatches: %s

                Optimized mismatches: %s
                """.formatted(settings.provider(), count, settings.pricing().currency(),
                settings.pricing().inputCostPer1kTokens(), settings.pricing().outputCostPer1kTokens(),
                baseline.usage.modelCalls(), optimized.usage.modelCalls(),
                average(baseline.usage.inputTokens(), count), average(optimized.usage.inputTokens(), count),
                average(baseline.usage.contextTokens(), count), average(optimized.usage.contextTokens(), count),
                average(baseline.usage.historyTokens(), count), average(optimized.usage.historyTokens(), count),
                average(baseline.usage.outputTokens(), count), average(optimized.usage.outputTokens(), count),
                average(baseline.usage.totalTokens(), count), average(optimized.usage.totalTokens(), count),
                settings.pricing().currency(), averageCost(baseline.usage, count), averageCost(optimized.usage, count),
                count - baseline.failures.size(), count, count - optimized.failures.size(), count,
                baseline.refusals, unsupported, optimized.refusals, unsupported, baseline.failures, optimized.failures);
    }

    private static String average(long value, int count) {
        return String.format(Locale.ROOT, "%.2f", (double) value / count);
    }

    private static BigDecimal averageCost(UsageLedger.Report usage, int count) {
        return usage.estimatedCost().divide(BigDecimal.valueOf(count), 8, RoundingMode.HALF_UP);
    }

    private record Case(String question, Expected expected) {}

    private record Expected(String source, String text) {
        boolean matches(ChatService.Reply reply) {
            return source == null
                    ? reply.sources().isEmpty() && ChatService.NOT_FOUND.equals(reply.answer())
                    : reply.sources().equals(List.of(source)) && reply.answer().contains(text);
        }
    }

    private record Run(UsageLedger.Report usage, int refusals, List<String> failures) {}
}
