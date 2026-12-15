package com.example.policychat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Component;

@Component
final class PolicyIndex {
    private static final Pattern WORD = Pattern.compile("[a-z0-9]+");
    private static final Set<String> STOP = Set.of(
            "a", "am", "an", "and", "are", "at", "be", "by", "can", "could", "company", "do", "does",
            "employee", "for", "from", "get", "have", "how", "i", "if", "in", "is", "it", "many",
            "me", "my", "of", "on", "or", "our", "per", "provide", "should", "that", "the", "their",
            "them", "they", "this", "to", "use", "usually", "was", "we", "what", "when", "where",
            "which", "who", "will", "with", "would", "year", "you", "your");
    private static final Map<String, String> WORD_FORMS = Map.ofEntries(
            Map.entry("vacations", "leave"),
            Map.entry("acknowledges", "acknowledge"), Map.entry("deadlines", "deadline"),
            Map.entry("entitlements", "entitlement"), Map.entry("reimbursements", "reimbursement"),
            Map.entry("services", "service"), Map.entry("yearly", "annual"),
            Map.entry("holidays", "leave"), Map.entry("tickets", "ticket"),
            Map.entry("programs", "program"),
            Map.entry("hours", "hour"),
            Map.entry("passwords", "password"), Map.entry("days", "day"), Map.entry("provided", "provide"), Map.entry("allowed", "eligible"),
            Map.entry("eligibility", "eligible"), Map.entry("acknowledgement", "acknowledge"),
            Map.entry("approve", "approval"), Map.entry("approves", "approval"),
            Map.entry("approvals", "approval"),
            Map.entry("acknowledgment", "acknowledge"), Map.entry("acknowledged", "acknowledge"),
            Map.entry("employer", "company"), Map.entry("employees", "employee"),
            Map.entry("reimbursable", "reimbursement"), Map.entry("reimbursed", "reimbursement"),
            Map.entry("reimburse", "reimbursement"), Map.entry("expenses", "expense"),
            Map.entry("claims", "claim"), Map.entry("submitted", "submit"), Map.entry("meals", "meal"),
            Map.entry("submission", "submit"), Map.entry("submitting", "submit"),
            Map.entry("covered", "cover"), Map.entry("coverage", "cover"),
            Map.entry("incidents", "incident"), Map.entry("messages", "message"),
            Map.entry("requests", "request"), Map.entry("reported", "report"),
            Map.entry("reporting", "report"), Map.entry("receive", "provide"),
            Map.entry("pasted", "paste"), Map.entry("certifications", "certification"));
    private static final Set<String> GENERIC = Set.of(
            "day", "eligible", "limit", "normal", "normally", "working", "quickly", "soon", "time",
            "policy", "available", "maximum", "much", "more", "week", "every", "information");
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(and\\b|what about\\b|how about\\b|.*\\b(it|that|those|them|there|same)\\b)",
            Pattern.CASE_INSENSITIVE);

    record Chunk(int id, String source, String title, String heading, String text) {}
    record Hit(Chunk chunk, double score) {}
    private record Vector(Chunk chunk, Set<String> heading, Set<String> terms, Map<String, Double> weights) {}

    private final List<Vector> vectors;
    private final Map<String, Double> idf;

    private final PgPolicyStore database;
    final boolean semantic;

    PolicyIndex(ResourcePatternResolver resources) throws IOException {
        this(resources, "", "", null);
    }

    @Autowired
    PolicyIndex(ResourcePatternResolver resources,
                @Value("${policy.jdbc-url:}") String url,
                @Value("${policy.password-file:}") String passwordFile,
                AiSettings settings) throws IOException {
        semantic = settings != null && settings.provider() == AiSettings.Provider.GEMINI;
        if (semantic && url.isBlank()) throw new IllegalStateException("Enable pgvector for Gemini retrieval");
        var documents = resources.getResources("classpath*:/policies/*.txt");
        Arrays.sort(documents, Comparator.comparing(resource -> resource.getFilename()));
        var chunks = new ArrayList<Chunk>();
        for (var document : documents) {
            try (var stream = document.getInputStream()) {
                var lines = new String(stream.readAllBytes(), StandardCharsets.UTF_8).lines().toList();
                String title = lines.get(0);
                for (String line : lines.subList(1, lines.size())) {
                    int colon = line.indexOf(':');
                    if (colon < 1 || line.startsWith("Purpose:") || line.startsWith("Important:")) {
                        continue;
                    }
                    chunks.add(new Chunk(chunks.size() + 1, document.getFilename(), title,
                            line.substring(0, colon), line.substring(colon + 1).strip()));
                }
            }
        }
        if (documents.length != 7 || chunks.stream().map(Chunk::source).distinct().count() != 7) {
            throw new IllegalStateException("Expected seven nonempty policy documents");
        }

        var counts = new HashMap<String, Integer>();
        chunks.forEach(chunk -> terms(searchText(chunk)).forEach(term -> counts.merge(term, 1, Integer::sum)));
        var weights = new HashMap<String, Double>();
        counts.forEach((term, count) -> weights.put(term, 1 + Math.log((chunks.size() + 1.0) / (count + 1.0))));
        idf = Map.copyOf(weights);
        vectors = chunks.stream().map(chunk -> {
            Set<String> heading = terms(chunk.heading());
            Set<String> terms = terms(searchText(chunk));
            return new Vector(chunk, heading, terms, embed(terms, heading));
        }).toList();
        database = url.isBlank() ? null : new PgPolicyStore(url, passwordFile,
                idf.keySet().stream().sorted().toList(), chunks, vectors.stream().map(Vector::weights).toList(),
                semantic ? new GeminiEmbeddings(settings.apiKey()) : null);
    }

    List<Hit> search(String query, List<String> previousSources, int topK) {
        Set<String> words = terms(query);
        Map<String, Double> queryVector = embed(words, Set.of());
        var scores = database == null || semantic ? null : database.scores(queryVector);
        boolean followUp = FOLLOW_UP.matcher(query).find();
        boolean asksAboutRollover = words.contains("rollover");
        boolean asksAboutEligibility = words.contains("eligible");
        boolean asksAboutRemoteApproval = words.contains("remote") && words.contains("approval");
        return vectors.stream().map(vector -> {
                    long headingOverlap = words.stream().filter(vector.heading()::contains).count();
                    long contentOverlap = words.stream().filter(vector.terms()::contains)
                            .filter(word -> !GENERIC.contains(word)).count();
                    double score = scores == null ? similarity(queryVector, vector.weights())
                            : scores.get(vector.chunk().id());
                    if ((headingOverlap == 0 && contentOverlap == 0) || !covers(words, vector)) {
                        return new Hit(vector.chunk(), 0);
                    }
                    if (followUp && previousSources.contains(vector.chunk().source())) {
                        score += 0.12;
                    }
                    if (asksAboutRollover && vector.heading().contains("rollover")) {
                        score += 0.28;
                    }
                    // Prefer an explicit eligibility section when the question also matches its policy topic.
                    boolean matchesRemoteApproval = asksAboutRemoteApproval
                            && vector.terms().contains("remote") && vector.terms().contains("approval");
                    if (vector.heading().contains("eligible") && contentOverlap > 0
                            && (asksAboutEligibility || matchesRemoteApproval)) {
                        score += 0.28;
                    }
                    return new Hit(vector.chunk(), Math.min(score, 1.0));
                })
                .sorted(Comparator.comparingDouble(Hit::score).reversed()
                        .thenComparingInt(hit -> hit.chunk().id()))
                .limit(topK)
                .toList();
    }

    // A shared topic is insufficient when the question adds a different qualifier.
    private static final Set<String> FILLER = Set.of("about", "its", "please", "tell", "explain",
            "each", "during", "every", "there", "also", "ever", "any", "s", "need", "may",
            "three", "two", "one", "allowed", "allow", "entitled", "entitlement", "rules",
            "rule", "permitted", "possible", "want", "know", "helpdesk", "normally", "more",
            "quickly", "soon", "available", "eligible", "policy", "much", "maximum", "limit");
    private static boolean covers(Set<String> words, Vector vector) {
        for (String term : words) {
            if (vector.terms().contains(term) || FILLER.contains(term) || term.matches("[0-9]+")) continue;
            if (term.equals("deadline") && vector.terms().contains("submit") && vector.terms().contains("day")) continue;
            if (term.equals("cost") && vector.terms().contains("inr")) continue;
            if (term.equals("remote") && vector.chunk().source().equals("Work_From_Home_Policy.txt")) continue;
            return false;
        }
        return true;
    }

    List<Hit> rerank(String question, List<Hit> hits, int topK) {
        var scores = database.semanticScores(question);
        return hits.stream().map(hit -> {
            double cosine = scores.get(hit.chunk().id());
            double score = hit.score() <= 0 || cosine < 0.2 ? 0 : 0.55 * hit.score() + 0.45 * cosine;
            return new Hit(hit.chunk(), score);
        }).sorted(Comparator.comparingDouble(Hit::score).reversed()).limit(topK).toList();
    }

    static Set<String> terms(String text) {
        String normalized = text.toLowerCase(Locale.ROOT)
                .replaceAll("\\bi['\\u2019]m\\b", "i am")
                .replaceAll("\\b(work[ -]+from[ -]+home|wfh|work remotely|remote work)\\b", "remote")
                .replaceAll("\\b(annual vacation|vacation|paid time off)\\b", "annual leave")
                .replaceAll("\\b(carry forward|carried forward|carry over)\\b", "rollover")
                .replaceAll("\\bit (?=support|ticket|acknowledge|ever|incident|ask)", "helpdesk ")
                .replaceAll("\\bhelp desk\\b", "helpdesk");
        Set<String> terms = new HashSet<>();
        var matcher = WORD.matcher(normalized);
        while (matcher.find()) {
            String word = WORD_FORMS.getOrDefault(matcher.group(), matcher.group());
            if (!STOP.contains(word)) {
                terms.add(word);
            }
        }
        return terms;
    }

    private static String searchText(Chunk chunk) {
        return chunk.title() + " " + chunk.heading() + " " + chunk.text();
    }

    private Map<String, Double> embed(Set<String> words, Set<String> boosted) {
        Map<String, Double> weights = new HashMap<>();
        double squareSum = 0;
        for (String word : words) {
            double weight = idf.getOrDefault(word, 2.0);
            if (GENERIC.contains(word)) {
                weight *= 0.35;
            }
            if (boosted.contains(word)) {
                weight *= 2;
            }
            weights.put(word, weight);
            squareSum += weight * weight;
        }
        double norm = Math.sqrt(squareSum);
        weights.replaceAll((word, weight) -> weight / norm);
        return weights;
    }

    private static double similarity(Map<String, Double> query, Map<String, Double> document) {
        return query.entrySet().stream()
                .mapToDouble(word -> word.getValue() * document.getOrDefault(word.getKey(), 0.0))
                .sum();
    }
}
