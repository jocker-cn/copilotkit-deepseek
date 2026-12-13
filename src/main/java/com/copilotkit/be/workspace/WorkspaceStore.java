package com.copilotkit.be.workspace;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/** JSON values under a configurable workspace namespace. Redis owns all durable state. */
@Component
public class WorkspaceStore {
    private final StringRedisTemplate redis;
    private final HashOperations<String, String, String> hashes;
    private final JsonMapper mapper;
    private final String prefix;

    public WorkspaceStore(StringRedisTemplate redis, JsonMapper mapper,
                          @Value("${copilot.redis.prefix:copilotkit:v1}") String prefix) {
        this.redis = redis;
        this.hashes = redis.opsForHash();
        this.mapper = mapper;
        this.prefix = prefix + ":";
    }

    public String encode(Object value) {
        return mapper.writeValueAsString(value);
    }

    public <T> T decode(String value, Class<T> type) {
        return value == null ? null : mapper.readValue(value, type);
    }

    public String get(String collection, String id) {
        return hashes.get(prefix + collection, id);
    }

    public Map<String, String> entries(String collection) {
        return hashes.entries(prefix + collection);
    }

    public boolean insert(String collection, String id, Object value) {
        return hashes.putIfAbsent(prefix + collection, id, encode(value));
    }

    // Compare the exact head read by this request. Publish content and metadata in one operation.
    // A removed id cannot be reused to redirect a pinned reference to a different resource.
    private static final DefaultRedisScript<Long> COMMIT = new DefaultRedisScript<>("""
            local head = redis.call('HGET', KEYS[1], ARGV[1]) or ''
            if head ~= ARGV[2] then return 0 end
            if ARGV[4] ~= '' then
              if redis.call('HSETNX', KEYS[2], ARGV[4], ARGV[5]) == 0 then return 0 end
            elseif ARGV[5] ~= '' then
              redis.call('HSET', KEYS[2], 'current', ARGV[5])
            end
            if ARGV[3] == '' then
              redis.call('HDEL', KEYS[1], ARGV[1])
            else
              redis.call('HSET', KEYS[1], ARGV[1], ARGV[3])
            end
            return 1
            """, Long.class);

    public boolean compareAndSet(String collection, String id, String previous, Object head, String version, Object content) {
        String key = prefix + collection;
        Long result = redis.execute(COMMIT, List.of(key, key + ":" + id), id,
                previous == null ? "" : previous, head == null ? "" : encode(head),
                version == null ? "" : version, content == null ? "" : encode(content));
        return Long.valueOf(1).equals(result);
    }

    public boolean accept(String threadId, String submissionId) {
        String key = prefix + "submission:" + threadId.length() + ":" + threadId + ":" + submissionId;
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, "1", Duration.ofDays(1)));
    }
}
