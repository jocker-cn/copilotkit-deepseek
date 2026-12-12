package com.copilotkit.be.history;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

@Service
public class ChatHistoryService {
    private static final int DEFAULT_RECENT_LIMIT = 10;
    private final StringRedisTemplate redis;
    private final JsonMapper mapper;
    private final String prefix;

    public ChatHistoryService(StringRedisTemplate redis, JsonMapper mapper,
                              @Value("${copilot.redis.prefix:copilotkit:v1}") String prefix) {
        this.redis = redis;
        this.mapper = mapper;
        this.prefix = prefix + ":model:";
    }

    public ChatThread createThread() {
        String id = "thread-" + UUID.randomUUID();
        Instant now = Instant.now();
        redis.opsForHash().put(prefix + "threads", id, now.toString());
        return new ChatThread(id, "New chat", List.of(), now, now);
    }

    public List<ChatThread> listThreads() {
        var threads = redis.<String, String>opsForHash().entries(prefix + "threads");
        if (threads.isEmpty()) return List.of(createThread());
        return threads.entrySet().stream().map(entry -> {
            String id = entry.getKey();
            var messages = readRange(id, 0);
            var title = messages.stream().filter(m -> "user".equals(m.role())).map(ChatHistoryMessage::content)
                    .filter(content -> content != null && !content.isBlank()).findFirst()
                    .map(this::truncateTitle).orElse("New chat");
            Instant created = Instant.parse(entry.getValue());
            return new ChatThread(id, title, messages, created, messages.isEmpty() ? created : messages.getLast().createdAt());
        }).sorted(Comparator.comparing(ChatThread::updatedAt).reversed()).toList();
    }

    public List<ChatHistoryMessage> getRecentMessages(String threadId) {
        return getRecentMessages(threadId, DEFAULT_RECENT_LIMIT);
    }

    public List<ChatHistoryMessage> getRecentMessages(String threadId, int limit) {
        return limit <= 0 ? List.of() : readRange(threadId, -limit);
    }

    private List<ChatHistoryMessage> readRange(String threadId, int start) {
        var items = redis.opsForList().range(prefix + "messages:" + threadId, start, -1);
        return items.stream().map(item -> mapper.readValue(item, ChatHistoryMessage.class)).toList();
    }

    private static final DefaultRedisScript<Long> APPEND = new DefaultRedisScript<>("""
            redis.call('HSETNX', KEYS[1], ARGV[1], ARGV[2])
            return redis.call('RPUSH', KEYS[2], ARGV[3])
            """, Long.class);

    public void append(String threadId, ChatHistoryMessage message) {
        redis.execute(APPEND, List.of(prefix + "threads", prefix + "messages:" + threadId), threadId,
                message.createdAt().toString(), mapper.writeValueAsString(message));
    }

    private String truncateTitle(String content) {
        String normalized = content.replaceAll("\\s+", " ").trim();
        if (normalized.length() <= 24) return normalized;
        return normalized.substring(0, 24) + "...";
    }
}
