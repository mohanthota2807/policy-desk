package com.example.policychat;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
final class UsageLedger {
    record Usage(int inputTokens, int contextTokens, int historyTokens, int outputTokens,
                 int totalTokens, BigDecimal estimatedCost, String currency, boolean estimatedTokens) {}

    record Report(LocalDate utcDate, String currency, long requests, long modelCalls, long rateLimited,
                  long budgetBlocked, long failedCalls, long inputTokens, long contextTokens,
                  long historyTokens, long outputTokens, long totalTokens, BigDecimal estimatedCost,
                  long unconfirmedTokens, BigDecimal unconfirmedCost,
                  long inFlightTokens, BigDecimal inFlightCost) {}

    private record DayKey(String owner, LocalDate day) {}
    private static final Duration WINDOW = Duration.ofMinutes(1);
    private final Clock clock;
    private final AiSettings settings;
    private final Map<DayKey, Daily> daily = new HashMap<>();
    private final Map<String, ArrayDeque<Instant>> windows = new HashMap<>();

    UsageLedger(Clock clock, AiSettings settings) {
        this.clock = clock;
        this.settings = settings;
    }

    synchronized Attempt admit(String owner) {
        Instant now = clock.instant();
        Daily day = daily.computeIfAbsent(new DayKey(owner, dayAt(now)), key -> new Daily(key.day()));
        day.requests++;
        var window = windows.computeIfAbsent(owner, ignored -> new ArrayDeque<>());
        prune(window, now);
        if (window.size() >= settings.requestsPerMinute()) {
            day.rateLimited++;
            long remainingMillis = Duration.between(now, window.getFirst().plus(WINDOW)).toMillis();
            throw new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "rate_limit",
                    "Too many requests. Try again shortly.", Math.max(1, (remainingMillis + 999) / 1000));
        }
        window.addLast(now);
        return new Attempt(day);
    }

    synchronized Reservation reserve(Attempt attempt, PromptBuilder.Prompt prompt, int output) {
        Daily day = attempt.day;
        long tokens = (long) prompt.inputTokens() + output;
        BigDecimal cost = settings.pricing().cost(prompt.inputTokens(), output);
        if (day.input + day.output + day.pendingTokens + day.unconfirmedTokens + tokens
                > settings.budget().maxDailyTokensPerUser()
                || day.cost.add(day.pendingCost).add(day.unconfirmedCost).add(cost)
                        .compareTo(settings.budget().maxDailyCostPerUser()) > 0) {
            day.budgetBlocked++;
            throw new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "daily_budget",
                    "This request would exceed the daily AI budget. The budget resets at midnight UTC.");
        }
        day.pendingTokens += tokens;
        day.pendingCost = day.pendingCost.add(cost);
        day.modelCalls++;
        return new Reservation(day, tokens, cost);
    }

    synchronized Usage complete(Reservation hold, PromptBuilder.Prompt prompt, ModelClient.Completion result) {
        Daily day = resolve(hold);
        Usage usage = new Usage(result.inputTokens(), prompt.contextTokens(), prompt.historyTokens(),
                result.outputTokens(), result.inputTokens() + result.outputTokens(),
                settings.pricing().cost(result.inputTokens(), result.outputTokens()),
                settings.pricing().currency(), settings.provider() == AiSettings.Provider.LOCAL);
        day.input += usage.inputTokens();
        day.context += usage.contextTokens();
        day.history += usage.historyTokens();
        day.output += usage.outputTokens();
        day.cost = day.cost.add(usage.estimatedCost());
        return usage;
    }

    synchronized void fail(Reservation hold) {
        Daily day = resolve(hold);
        day.failedCalls++;
        // A timed-out provider may have completed the request and billed it.
        if (settings.provider() == AiSettings.Provider.OPENAI) {
            day.unconfirmedTokens += hold.tokens;
            day.unconfirmedCost = day.unconfirmedCost.add(hold.cost);
        }
    }

    Usage noCall() {
        return new Usage(0, 0, 0, 0, 0, BigDecimal.ZERO, settings.pricing().currency(), false);
    }

    synchronized Report report(String owner) {
        LocalDate today = dayAt(clock.instant());
        var day = daily.getOrDefault(new DayKey(owner, today), new Daily(today));
        return new Report(day.date, settings.pricing().currency(), day.requests, day.modelCalls, day.rateLimited,
                day.budgetBlocked, day.failedCalls, day.input, day.context, day.history, day.output,
                day.input + day.output, day.cost, day.unconfirmedTokens, day.unconfirmedCost,
                day.pendingTokens, day.pendingCost);
    }

    @Scheduled(fixedDelay = 60000)
    synchronized void prune() {
        Instant now = clock.instant();
        windows.values().removeIf(window -> {
            prune(window, now);
            return window.isEmpty();
        });
        daily.values().removeIf(day -> day.date.isBefore(dayAt(now).minusDays(1)) && day.pendingTokens == 0);
    }

    private static void prune(ArrayDeque<Instant> window, Instant now) {
        while (!window.isEmpty() && !window.getFirst().plus(WINDOW).isAfter(now)) {
            window.removeFirst();
        }
    }

    private static LocalDate dayAt(Instant now) {
        return now.atZone(ZoneOffset.UTC).toLocalDate();
    }

    private static Daily resolve(Reservation hold) {
        if (hold.resolved) {
            throw new IllegalStateException("Reservation already settled");
        }
        hold.resolved = true;
        hold.day.pendingTokens -= hold.tokens;
        hold.day.pendingCost = hold.day.pendingCost.subtract(hold.cost);
        return hold.day;
    }

    static final class Attempt {
        private final Daily day;

        private Attempt(Daily day) {
            this.day = day;
        }
    }

    static final class Reservation {
        private final Daily day;
        private final long tokens;
        private final BigDecimal cost;
        private boolean resolved;

        private Reservation(Daily day, long tokens, BigDecimal cost) {
            this.day = day;
            this.tokens = tokens;
            this.cost = cost;
        }
    }

    private static final class Daily {
        final LocalDate date;
        long requests;
        long modelCalls;
        long rateLimited;
        long budgetBlocked;
        long failedCalls;
        long input;
        long context;
        long history;
        long output;
        long pendingTokens;
        long unconfirmedTokens;
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal pendingCost = BigDecimal.ZERO;
        BigDecimal unconfirmedCost = BigDecimal.ZERO;

        Daily(LocalDate date) {
            this.date = date;
        }
    }
}
