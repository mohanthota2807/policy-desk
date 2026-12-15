package com.example.policychat;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
final class ChatService {
    static final String NOT_FOUND = "I could not find that information in the available knowledge base.";
    private static final Pattern IDS = Pattern.compile("[1-9][0-9]{0,5}(\\s*,\\s*[1-9][0-9]{0,5}){0,2}");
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
        var conversation = conversations.find(owner, id);
        synchronized (conversation) {
            conversations.touch(conversation);
            return new History(id, conversation.history());
        }
    }

    void clear(String owner, UUID id) {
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
        var hits = index.search(question, previousSources, topK);
        var prompt = prompts.build(question, history, hits, mode);
        if (prompt.evidence().stream().noneMatch(hit -> hit.score() >= settings.minimumScore())) {
            return new Reply(conversation.id, NOT_FOUND, List.of(), ledger.noCall());
        }

        int maxOutput = optimized ? Math.min(settings.maxOutputTokens(), 32) : settings.maxOutputTokens();
        var reservation = ledger.reserve(attempt, prompt, maxOutput);
        ModelClient.Completion completion;
        try {
            completion = model.select(prompt, maxOutput);
        } catch (RuntimeException failure) {
            ledger.fail(reservation);
            throw failure;
        }
        var usage = ledger.complete(reservation, prompt, completion);
        var selected = selectedChunks(prompt, completion.selection());
        if (selected.isEmpty() || completion.outputTokens() > maxOutput
                || completion.inputTokens() > settings.maxInputTokens()) {
            return new Reply(conversation.id, NOT_FOUND, List.of(), usage);
        }
        var excerpts = selected.stream().map(PolicyIndex.Chunk::text).toList();
        var sources = selected.stream().map(PolicyIndex.Chunk::source).distinct().toList();
        return new Reply(conversation.id, String.join("\n\n", excerpts), sources, usage);
    }

    private List<PolicyIndex.Chunk> selectedChunks(PromptBuilder.Prompt prompt, String selection) {
        String output = selection.strip();
        if (!IDS.matcher(output).matches()) {
            return List.of();
        }
        var ids = Arrays.stream(output.split(",")).map(String::strip).map(Integer::parseInt).distinct().toList();
        var selected = prompt.evidence().stream()
                .filter(hit -> hit.score() >= settings.minimumScore() && ids.contains(hit.chunk().id()))
                .map(PolicyIndex.Hit::chunk).toList();
        return selected.size() == ids.size() ? selected : List.of();
    }
}
