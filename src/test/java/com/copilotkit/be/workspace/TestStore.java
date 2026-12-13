package com.copilotkit.be.workspace;

import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.mockito.Mockito.mock;

/** Isolated store for non-Redis unit tests. */
public final class TestStore extends WorkspaceStore {
    private final Map<String, Map<String, String>> data = new HashMap<>();
    private final Set<String> accepted = new HashSet<>();

    public TestStore() {
        super(mock(StringRedisTemplate.class), JsonMapper.builder().build(), "unit");
    }

    @Override public String get(String group, String id) {
        return entries(group).get(id);
    }

    @Override public Map<String, String> entries(String group) {
        return data.computeIfAbsent(group, unused -> new HashMap<>());
    }

    @Override public boolean insert(String group, String id, Object value) {
        return entries(group).putIfAbsent(id, encode(value)) == null;
    }

    @Override public synchronized boolean compareAndSet(String group, String id, String previous, Object next,
                                                        String version, Object content) {
        if (!Objects.equals(get(group, id), previous)) return false;
        if (version != null && !insert(group + ":" + id, version, content)) return false;
        if (version == null && content != null) entries(group + ":" + id).put("current", encode(content));
        if (next == null) entries(group).remove(id);
        else entries(group).put(id, encode(next));
        return true;
    }

    @Override public boolean accept(String thread, String submission) {
        return accepted.add(thread + "/" + submission);
    }
}
