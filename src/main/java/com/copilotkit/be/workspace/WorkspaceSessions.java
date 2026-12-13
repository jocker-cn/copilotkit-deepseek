package com.copilotkit.be.workspace;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.copilotkit.be.workspace.WorkspaceErrors.*;

/** Renderable Agent A transcript. This is never used as model history or a source of executable commands. */
@RestController
@RequestMapping("/api/workspace/sessions")
public class WorkspaceSessions {
    public record Session(String id, String title, int revision, long updatedAt) {}
    public record Title(@NotBlank @Size(max = 160) String title) {}
    public record Transcript(int revision, @NotNull List<@NotNull Map<String, Object>> messages) {}

    private static final String SESSIONS = "sessions";
    private static final Set<String> ROLES = Set.of("user", "assistant", "tool", "system", "developer", "activity", "reasoning");
    private final WorkspaceStore store;

    public WorkspaceSessions(WorkspaceStore store) {
        this.store = store;
    }

    @GetMapping
    public List<Session> list() {
        var sessions = store.entries(SESSIONS);
        if (sessions.isEmpty()) {
            // Concurrent first visits share a single initial conversation.
            store.insert(SESSIONS, "extension-poc", empty("extension-poc"));
            sessions = store.entries(SESSIONS);
        }
        return sessions.values().stream().map(value -> store.decode(value, Session.class))
                .sorted(Comparator.comparingLong(Session::updatedAt).reversed()).toList();
    }

    private Session empty(String id) {
        return new Session(id, "新对话", 0, System.currentTimeMillis());
    }

    @PostMapping
    public Session create() {
        Session session = empty(UUID.randomUUID().toString());
        if (!store.insert(SESSIONS, session.id(), session)) throw conflict();
        return session;
    }

    @GetMapping("/{id}")
    public Session session(@PathVariable String id) {
        return require(store.get(SESSIONS, id));
    }

    private Session require(String raw) {
        if (raw == null) throw missing();
        return store.decode(raw, Session.class);
    }

    @PutMapping("/{id}/title")
    public Session rename(@PathVariable String id, @Valid @RequestBody Title title) {
        String raw = store.get(SESSIONS, id);
        Session current = require(raw);
        Session next = new Session(id, title.title().strip(), current.revision(), System.currentTimeMillis());
        if (!store.compareAndSet(SESSIONS, id, raw, next, null, null)) throw conflict();
        return next;
    }

    @GetMapping("/{id}/messages")
    public Transcript history(@PathVariable String id) {
        session(id);
        String data = store.get(SESSIONS + ":" + id, "current");
        return data == null ? new Transcript(0, List.of()) : store.decode(data, Transcript.class);
    }

    @PutMapping("/{id}/messages")
    public Session save(@PathVariable String id, @Valid @RequestBody Transcript input) {
        String raw = store.get(SESSIONS, id);
        Session current = require(raw);
        if (current.revision() != input.revision()) throw conflict();
        var ids = new HashSet<String>();
        for (var item : input.messages()) {
            if (!(item.get("id") instanceof String messageId) || messageId.isBlank() || !ids.add(messageId)
                    || !(item.get("role") instanceof String role) || !ROLES.contains(role)) {
                throw new IllegalArgumentException("消息标识重复或消息类型无效。");
            }
        }
        Session next = new Session(id, current.title(), current.revision() + 1, System.currentTimeMillis());
        Transcript transcript = new Transcript(next.revision(), input.messages());
        if (!store.compareAndSet(SESSIONS, id, raw, next, null, transcript)) throw conflict();
        return next;
    }
}
