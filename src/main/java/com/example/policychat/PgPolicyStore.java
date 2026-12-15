package com.example.policychat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.UUID;
import org.springframework.http.HttpStatus;

final class PgPolicyStore {
    private final String url;
    private final String password;
    private final List<String> vocabulary;
    private final int size;
    private final String revision;
    private final GeminiEmbeddings semantic;

    PgPolicyStore(String url, String passwordFile, List<String> vocabulary,
                  List<PolicyIndex.Chunk> chunks, List<Map<String, Double>> weights, GeminiEmbeddings semantic) throws IOException {
        this.semantic = semantic;
        this.url = url;
        this.password = Files.readString(Path.of(passwordFile)).strip();
        this.vocabulary = vocabulary;
        this.size = chunks.size();
        var rows = weights.stream().map(this::encode).toList();
        revision = UUID.nameUUIDFromBytes((vocabulary.toString() + chunks + rows + (semantic == null ? "" : GeminiEmbeddings.MODEL + GeminiEmbeddings.DIMENSIONS))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        try (var db = connect()) {
            db.setAutoCommit(false);
            try (var sql = db.createStatement()) {
                sql.execute("""
                        CREATE TABLE IF NOT EXISTS policy_chunks (
                          revision text, id integer, source text NOT NULL, heading text NOT NULL,
                          passage text NOT NULL, embedding vector NOT NULL,
                          PRIMARY KEY (revision, id))
                        """);
            }
            if (semantic != null) {
                try (var count = db.prepareStatement("SELECT count(*) FROM policy_chunks WHERE revision=?")) {
                    count.setString(1, revision);
                    try (var records = count.executeQuery()) {
                        records.next();
                        if (records.getInt(1) == size) {
                            db.commit();
                            return;
                        }
                    }
                }
                rows = semantic.embed(chunks.stream().map(c -> "title: " + c.title() + " | text: "
                        + c.heading() + " " + c.text()).toList());
            }
            try (var insert = db.prepareStatement("""
                    INSERT INTO policy_chunks(revision,id,source,heading,passage,embedding)
                    VALUES (?,?,?,?,?,?::vector) ON CONFLICT (revision,id) DO NOTHING
                    """)) {
                for (var chunk : chunks) {
                    insert.setString(1, revision);
                    insert.setInt(2, chunk.id());
                    insert.setString(3, chunk.source());
                    insert.setString(4, chunk.heading());
                    insert.setString(5, chunk.text());
                    insert.setString(6, rows.get(chunk.id() - 1));
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            db.commit();
        } catch (SQLException e) {
            throw new IOException("Could not initialize pgvector policy index", e);
        }
    }

    private Connection connect() throws SQLException {
        return DriverManager.getConnection(url, "policy_app", password);
    }

    // Keep out-of-vocabulary query mass in one dimension to preserve the cosine denominator.
    private String encode(Map<String, Double> weights) {
        var values = new StringJoiner(",", "[", "]");
        for (var word : vocabulary) values.add(weights.getOrDefault(word, 0.0).toString());
        double extra = weights.entrySet().stream().filter(e -> !vocabulary.contains(e.getKey()))
                .mapToDouble(e -> e.getValue() * e.getValue()).sum();
        return values.add(Double.toString(Math.sqrt(extra))).toString();
    }

    Map<Integer, Double> scores(Map<String, Double> query) {
        return scores(encode(query));
    }

    Map<Integer, Double> semanticScores(String question) {
        return scores(semantic.embed(List.of("task: question answering | query: " + question)).get(0));
    }

    private Map<Integer, Double> scores(String encoded) {
        var scores = new HashMap<Integer, Double>();
        // Score every section before applying follow-up boosts and top-K in Java.
        try (var db = connect(); var sql = db.prepareStatement("""
                SELECT id, 1 - (embedding <=> ?::vector) FROM policy_chunks WHERE revision = ?
                """)) {
            sql.setString(1, encoded);
            sql.setString(2, revision);
            try (var result = sql.executeQuery()) {
                while (result.next()) scores.put(result.getInt(1), result.getDouble(2));
            }
            if (scores.size() != size) throw new SQLException("Missing policy sections");
            return scores;
        } catch (SQLException error) {
            throw new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE,
                    "policy_store", "Policy search is temporarily unavailable.");
        }
    }
}
