package com.example.policychat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
                  long inFlightTokens, BigDecimal inFlightCost, long embeddingTokens) {}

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

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    RedisState redis;
    private final Map<String, io.github.bucket4j.Bucket> buckets = new HashMap<>();

    <T> T locked(String owner, java.util.function.Supplier<T> action) {
        if (redis == null) return action.get();
        return redis.locked(owner, () -> {
            refresh(owner);
            return action.get();
        });
    }

    private synchronized void refresh(String owner) {
        var date = dayAt(clock.instant());
        var key = new DayKey(owner, date);
        var totals = redis.get("usage:" + date + ":" + owner, Report.class);
        if (totals != null) load(owner, totals);
        else daily.remove(key);
        var times = redis.get("window:" + owner, Instant[].class);
        windows.put(owner, times == null ? new ArrayDeque<>() : new ArrayDeque<>(java.util.List.of(times)));
    }

    private record Snapshot(String owner, Report totals) {}
    private ObjectMapper mapper;
    private Path file;

    @org.springframework.beans.factory.annotation.Autowired
    synchronized void restore(ObjectMapper mapper,
            @org.springframework.beans.factory.annotation.Value("${usage.file:}") String location) throws IOException {
        if (location.isBlank()) return;
        this.mapper = mapper;
        file = Path.of(location).toAbsolutePath();
        Files.createDirectories(file.getParent());
        if (!Files.exists(file)) return;
        for (var snapshot : mapper.readValue(file.toFile(), Snapshot[].class)) {
            Report r = snapshot.totals();
            if (!r.utcDate().equals(dayAt(clock.instant()))) continue;
            load(snapshot.owner(), r);
        }
    }

    private void load(String owner, Report r) {
            if (!settings.pricing().currency().equals(r.currency())) {
                throw new IllegalStateException("Cannot change budget currency during the UTC day");
            }
            Daily d = new Daily(r.utcDate());
            d.requests = r.requests();
            d.modelCalls = r.modelCalls();
            d.rateLimited = r.rateLimited();
            d.budgetBlocked = r.budgetBlocked();
            d.failedCalls = r.failedCalls();
            d.embeddingTokens = r.embeddingTokens();
            d.input = r.inputTokens();
            d.output = r.outputTokens();
            d.context = r.contextTokens();
            d.history = r.historyTokens();
            d.cost = r.estimatedCost();
            // Interrupted calls may already have been billed.
            d.unconfirmedTokens = r.unconfirmedTokens() + r.inFlightTokens();
            d.unconfirmedCost = r.unconfirmedCost().add(r.inFlightCost());
            daily.put(new DayKey(owner, d.date), d);
    }

    private void save(Daily day) {
        if (redis != null) {
            String owner = day.owner;
            redis.put("usage:" + day.date + ":" + owner, totals(day), Duration.ofDays(2));
            return;
        }
        if (file == null) return;
        LocalDate today = dayAt(clock.instant());
        var snapshots = daily.keySet().stream().filter(key -> key.day().equals(today))
                .map(key -> new Snapshot(key.owner(), report(key.owner()))).toList();
        Path temp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            mapper.writeValue(temp.toFile(), snapshots);
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) {
            throw new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, "usage_storage", "Cannot save daily usage.");
        }
    }

    synchronized Attempt admit(String owner) {
        Instant now = clock.instant();
        Daily day = daily.computeIfAbsent(new DayKey(owner, dayAt(now)), key -> new Daily(key.day()));
        day.owner = owner;
        day.requests++;
        var window = windows.computeIfAbsent(owner, ignored -> new ArrayDeque<>());
        prune(window, now);
        if (window.isEmpty()) buckets.remove(owner);
        var bucket = buckets.computeIfAbsent(owner, ignored -> io.github.bucket4j.Bucket.builder()
                .addLimit(limit -> limit.capacity(settings.requestsPerMinute())
                        .refillGreedy(settings.requestsPerMinute(), WINDOW)).build());
        if (window.size() >= settings.requestsPerMinute() || !bucket.tryConsume(1)) {
            day.rateLimited++;
            save(day);
            long remainingMillis = Duration.between(now, window.getFirst().plus(WINDOW)).toMillis();
            throw new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "rate_limit",
                    "Too many requests. Try again shortly.", Math.max(1, (remainingMillis + 999) / 1000));
        }
        window.addLast(now);
        if (redis != null) redis.put("window:" + owner, window, WINDOW);
        save(day);
        return new Attempt(day);
    }

    @org.springframework.beans.factory.annotation.Value("${ai.embedding-price:0.00020}")
    private BigDecimal embeddingPrice = new BigDecimal("0.00020");

    synchronized Usage chargeEmbedding(Attempt attempt, int tokens) {
        var day = attempt.day;
        if (embeddingPrice.signum() <= 0) throw new IllegalStateException("Configure a positive embedding rate");
        var cost = embeddingPrice.multiply(BigDecimal.valueOf(tokens)).movePointLeft(3);
        check(day, tokens, cost);
        day.input += tokens;
        day.cost = day.cost.add(cost);
        day.embeddingTokens += tokens;
        save(day);
        return new Usage(tokens, 0, 0, 0, tokens, cost, settings.pricing().currency(), true);
    }

    Usage combined(Usage query, Usage answer) {
        if (query.totalTokens() == 0) return answer;
        return new Usage(query.inputTokens() + answer.inputTokens(), answer.contextTokens(),
                answer.historyTokens(), answer.outputTokens(), query.totalTokens() + answer.totalTokens(),
                query.estimatedCost().add(answer.estimatedCost()), answer.currency(), true);
    }

    synchronized Reservation reserve(Attempt attempt, PromptBuilder.Prompt prompt, int output) {
        Daily day = attempt.day;
        long tokens = (long) prompt.inputTokens() + output;
        BigDecimal cost = settings.pricing().cost(prompt.inputTokens(), output);
        check(day, tokens, cost);
        day.pendingTokens += tokens;
        day.pendingCost = day.pendingCost.add(cost);
        day.modelCalls++;
        var hold = new Reservation(day, tokens, cost);
        try {
            save(day);
            return hold;
        } catch (RuntimeException error) {
            resolve(hold);
            day.modelCalls--;
            throw error;
        }
    }

    private void check(Daily day, long tokens, BigDecimal cost) {
        if (day.input + day.output + day.pendingTokens + day.unconfirmedTokens + tokens
                > settings.budget().maxDailyTokensPerUser()
                || day.cost.add(day.pendingCost).add(day.unconfirmedCost).add(cost)
                        .compareTo(settings.budget().maxDailyCostPerUser()) > 0) {
            day.budgetBlocked++;
            save(day);
            throw new ApiFailure(HttpStatus.TOO_MANY_REQUESTS, "daily_budget",
                    "This request would exceed the daily AI budget. The budget resets at midnight UTC.");
        }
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
        save(day);
        return usage;
    }

    synchronized void fail(Reservation hold) {
        Daily day = resolve(hold);
        day.failedCalls++;
        // A timed-out provider may have completed the request and billed it.
        if (settings.provider() == AiSettings.Provider.GEMINI) {
            day.unconfirmedTokens += hold.tokens;
            day.unconfirmedCost = day.unconfirmedCost.add(hold.cost);
        }
        save(day);
    }

    Usage noCall() {
        return new Usage(0, 0, 0, 0, 0, BigDecimal.ZERO, settings.pricing().currency(), false);
    }

    Report report(String owner) {
        if (redis != null) {
            var stored = redis.get("usage:" + dayAt(clock.instant()) + ":" + owner, Report.class);
            if (stored != null) return stored;
            return totals(new Daily(dayAt(clock.instant())));
        }
        return localReport(owner);
    }

    private synchronized Report localReport(String owner) {
        LocalDate today = dayAt(clock.instant());
        var day = daily.getOrDefault(new DayKey(owner, today), new Daily(today));
        return totals(day);
    }

    private Report totals(Daily day) {
        return new Report(day.date, settings.pricing().currency(), day.requests, day.modelCalls, day.rateLimited,
                day.budgetBlocked, day.failedCalls, day.input, day.context, day.history, day.output,
                day.input + day.output, day.cost, day.unconfirmedTokens, day.unconfirmedCost,
                day.pendingTokens, day.pendingCost, day.embeddingTokens);
    }

    @Scheduled(fixedDelay = 60000)
    synchronized void prune() {
        Instant now = clock.instant();
        windows.values().removeIf(window -> {
            prune(window, now);
            return window.isEmpty();
        });
        buckets.keySet().retainAll(windows.keySet());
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
        String owner;
        final LocalDate date;
        long requests;
        long modelCalls;
        long rateLimited;
        long budgetBlocked;
        long failedCalls;
        long embeddingTokens;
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
