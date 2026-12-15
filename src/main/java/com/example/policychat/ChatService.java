package com.example.policychat;

import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
final class ChatService {
    static final String NOT_FOUND = "I could not find that information in the available knowledge base.";
    private final AiSettings settings;
    private final PolicyIndex index;
    private final PromptBuilder prompts;
    private final ModelClient model;
    private final UsageLedger ledger;
    private final Conversations conversations;

    record Reply(UUID conversationId, String answer, List<String> sources, UsageLedger.Usage usage) {}
    record History(UUID conversationId, List<PromptBuilder.Turn> turns) {}

    ChatService(AiSettings settings, PolicyIndex index, PromptBuilder prompts, ModelClient model,
                UsageLedger ledger, Conversations conversations) {
        this.settings = settings;
        this.index = index;
        this.prompts = prompts;
        this.model = model;
        this.ledger = ledger;
        this.conversations = conversations;
    }

    Reply ask(String owner, UUID id, String message) {
        return ask(owner, id, message, settings.mode());
    }

    Reply ask(String owner, UUID id, String message, AiSettings.Mode mode) {
        return ledger.locked(owner, () -> process(owner, id, message, mode));
    }

    private Reply process(String owner, UUID id, String message, AiSettings.Mode mode) {
        String question = message.strip();
        if (question.isBlank() || question.length() > settings.maxMessageCharacters()) {
            throw new ApiFailure(HttpStatus.BAD_REQUEST, "invalid_message", "Enter a valid question within the character limit.");
        }
        var attempt = ledger.admit(owner);
        if (!prompts.fitsQuestion(question)) {
            throw new ApiFailure(HttpStatus.BAD_REQUEST, "input_limit", "The question exceeds the configured input token limit.");
        }

        var conversation = id == null ? conversations.create(owner) : conversations.find(owner, id);
        try {
            synchronized (conversation) {
                conversations.touch(conversation);
                var reply = answer(attempt, conversation, question, mode);
                conversations.touch(conversation);
                conversation.append(new PromptBuilder.Turn(question, reply.answer(), reply.sources()));
                conversations.persist(conversation);
                return reply;
            }
        } catch (RuntimeException error) {
            if (id == null) {
                conversations.remove(conversation);
            }
            throw error;
        }
    }

    History create(String owner) {
        var conversation = conversations.create(owner);
        return new History(conversation.id, List.of());
    }

    History history(String owner, UUID id) {
        return ledger.locked(owner, () -> readHistory(owner, id));
    }

    private History readHistory(String owner, UUID id) {
        var conversation = conversations.find(owner, id);
        synchronized (conversation) {
            conversations.touch(conversation);
            conversations.persist(conversation);
            return new History(id, conversation.history());
        }
    }

    void clear(String owner, UUID id) {
        ledger.locked(owner, () -> {
            clearHistory(owner, id);
            return true;
        });
    }

    private void clearHistory(String owner, UUID id) {
        var conversation = conversations.find(owner, id);
        synchronized (conversation) {
            conversations.touch(conversation);
            conversations.remove(conversation);
        }
    }

    private Reply answer(UsageLedger.Attempt attempt, Conversations.Conversation conversation,
                         String question, AiSettings.Mode mode) {
        var history = conversation.history();
        boolean optimized = mode == AiSettings.Mode.OPTIMIZED;
        int topK = optimized ? settings.topK() : settings.baselineTopK();
        int historyWindow = Math.min(history.size(), optimized ? settings.historyTurns() : settings.baselineHistoryTurns());
        List<String> previousSources = List.of();
        for (int i = history.size() - 1; i >= history.size() - historyWindow; i--) {
            if (!history.get(i).sources().isEmpty()) {
                previousSources = history.get(i).sources();
                break;
            }
        }
        var hits = index.search(question, previousSources, index.semantic ? Integer.MAX_VALUE : topK);
        var queryUsage = ledger.noCall();
        if (index.semantic) {
            if (hits.stream().noneMatch(hit -> hit.score() > 0)) {
                return new Reply(conversation.id, NOT_FOUND, List.of(), queryUsage);
            }
            queryUsage = ledger.chargeEmbedding(attempt, prompts.tokens("task: question answering | query: " + question));
            hits = index.rerank(question, hits, topK);
        }
        var prompt = prompts.build(question, history, hits, mode);
        if (prompt.evidence().stream().noneMatch(hit -> hit.score() >= settings.minimumScore())) {
            return new Reply(conversation.id, NOT_FOUND, List.of(), queryUsage);
        }

        // A valid response can contain at most one full passage.
        int longest = prompt.evidence().stream().mapToInt(hit -> prompts.tokens(hit.chunk().text())).max().orElse(0);
        int maxOutput = settings.provider() == AiSettings.Provider.GEMINI
                ? settings.maxOutputTokens() : Math.min(settings.maxOutputTokens(), longest + 8);
        if (model instanceof EvidenceModel provider && settings.provider() == AiSettings.Provider.GEMINI) {
            prompt = provider.measured(prompt);
        }
        var reservation = ledger.reserve(attempt, prompt, maxOutput);
        ModelClient.Completion completion;
        try {
            completion = model.select(prompt, maxOutput);
        } catch (RuntimeException failure) {
            ledger.fail(reservation);
            throw failure;
        }
        var usage = ledger.combined(queryUsage, ledger.complete(reservation, prompt, completion));
        String answer = completion.selection().strip();
        var match = prompt.evidence().stream()
                .filter(hit -> hit.score() >= settings.minimumScore() && hit.chunk().text().equals(answer))
                .findFirst();
        if (match.isEmpty() || completion.outputTokens() > maxOutput || prompts.tokens(answer) > maxOutput
                || completion.inputTokens() > settings.maxInputTokens()) {
            return new Reply(conversation.id, NOT_FOUND, List.of(), usage);
        }
        return new Reply(conversation.id, answer, List.of(match.get().chunk().source()), usage);
    }
}
