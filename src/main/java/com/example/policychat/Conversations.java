package com.example.policychat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
final class Conversations {
    private static final int MAX_CONVERSATIONS = 2000;
    private static final int MAX_TURNS = 40;
    private static final Duration TTL = Duration.ofHours(2);
    private final ConcurrentHashMap<UUID, Conversation> items = new ConcurrentHashMap<>();
    private final Clock clock;

    @Autowired(required = false)
    RedisState redis;

    void persist(Conversation c) {
        if (redis != null) redis.put("chat:" + c.owner + ":" + c.id, c.history(), TTL);
    }

    Conversations(Clock clock) {
        this.clock = clock;
    }

    synchronized Conversation create(String owner) {
        if (items.size() >= MAX_CONVERSATIONS) {
            throw new ApiFailure(HttpStatus.SERVICE_UNAVAILABLE, "conversation_capacity",
                    "Conversation capacity has been reached. Clear an existing conversation or try later.");
        }
        var conversation = new Conversation(UUID.randomUUID(), owner, clock.instant());
        if (redis != null) persist(conversation);
        else items.put(conversation.id, conversation);
        return conversation;
    }

    Conversation find(String owner, UUID id) {
        if (redis != null) {
            var turns = redis.get("chat:" + owner + ":" + id, PromptBuilder.Turn[].class);
            if (turns == null) throw missing();
            var restored = new Conversation(id, owner, clock.instant());
            restored.turns.addAll(List.of(turns));
            return restored;
        }
        Conversation conversation = items.get(id);
        if (conversation == null || !conversation.owner.equals(owner)) {
            throw missing();
        }
        return conversation;
    }

    void touch(Conversation conversation) {
        if (conversation.closed || expired(conversation)) {
            remove(conversation);
            throw missing();
        }
        conversation.lastAccess = clock.instant();
    }

    void remove(Conversation conversation) {
        synchronized (conversation) {
            if (redis != null) redis.delete("chat:" + conversation.owner + ":" + conversation.id);
            conversation.closed = true;
            conversation.turns.clear();
            items.remove(conversation.id, conversation);
        }
    }

    @Scheduled(fixedDelay = 60000)
    void expire() {
        for (Conversation conversation : items.values()) {
            if (expired(conversation)) {
                synchronized (conversation) {
                    if (expired(conversation)) {
                        remove(conversation);
                    }
                }
            }
        }
    }

    private boolean expired(Conversation conversation) {
        return !clock.instant().isBefore(conversation.lastAccess.plus(TTL));
    }

    private static ApiFailure missing() {
        return new ApiFailure(HttpStatus.NOT_FOUND, "conversation_not_found", "Conversation not found.");
    }

    static final class Conversation {
        final UUID id;
        final String owner;
        private final List<PromptBuilder.Turn> turns = new ArrayList<>();
        private volatile Instant lastAccess;
        private boolean closed;

        Conversation(UUID id, String owner, Instant now) {
            this.id = id;
            this.owner = owner;
            this.lastAccess = now;
        }

        List<PromptBuilder.Turn> history() {
            return List.copyOf(turns);
        }

        void append(PromptBuilder.Turn turn) {
            turns.add(turn);
            if (turns.size() > MAX_TURNS) {
                turns.remove(0);
            }
        }
    }
}
