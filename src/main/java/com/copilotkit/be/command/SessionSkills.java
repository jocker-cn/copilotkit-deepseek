package com.copilotkit.be.command;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

import java.util.HashMap;
import java.util.Map;

/** Explicitly registered SKILL.md instructions. No files, URLs, scripts or credentials are loaded. */
public final class SessionSkills {
    public record Publication(
            @NotBlank @Pattern(regexp = "[\\w.:-]{1,128}") String id,
            @Positive int revision,
            @NotBlank @Size(max = 65536) String instructions
    ) {}

    private record Key(String pluginId, int revision) {}
    private final Map<Key, String> instructions = new HashMap<>();

    public synchronized void register(Publication publication) {
        var key = new Key("skill:" + publication.id(), publication.revision());
        var existing = instructions.get(key);
        if (publication.id().equals("release-skill") && publication.revision() == 1
                || existing != null && !existing.equals(publication.instructions())) {
            throw new IllegalArgumentException("已登记的版本不可覆盖，请发布新版本。");
        }
        if (existing == null && instructions.size() >= 64) {
            throw new IllegalArgumentException("当前会话的 Skill 版本数已达上限。");
        }
        instructions.put(key, publication.instructions());
    }

    public synchronized String get(String pluginId, int revision) {
        return instructions.get(new Key(pluginId, revision));
    }
}
