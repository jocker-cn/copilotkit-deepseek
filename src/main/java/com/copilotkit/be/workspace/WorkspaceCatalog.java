package com.copilotkit.be.workspace;

import com.copilotkit.be.workspace.PluginManifest.Head;
import com.copilotkit.be.workspace.PluginManifest.Resource;
import com.copilotkit.be.workspace.SkillPackage.Summary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.copilotkit.be.workspace.WorkspaceErrors.*;

@Service
public class WorkspaceCatalog {
    public record Catalog(List<Head> plugins, List<Summary> skills, List<McpRegistry.Entry> mcp) {}
    private static final String PLUGINS = "plugins";
    private static final String SKILLS = "skills";
    private static final String RELEASE = "release-skill";
    private final WorkspaceStore store;
    private final McpRegistry mcp;
    private final Map<String, Head> defaults = new LinkedHashMap<>();

    public WorkspaceCatalog(WorkspaceStore store, McpRegistry mcp) throws IOException {
        this.mcp = mcp;
        this.store = store;
        var file = new ClassPathResource("workspace-plugins.json");
        for (var plugin : store.decode(file.getContentAsString(StandardCharsets.UTF_8), PluginManifest[].class)) {
            defaults.put(plugin.id(), new Head(plugin, true, true));
        }
    }

    private static SkillPackage.File textFile(String path, String text) {
        return new SkillPackage.File(path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static final SkillPackage EXAMPLE = new SkillPackage(RELEASE, 1, "发布风险检查", "release-risk-review",
            List.of(), List.of(textFile("SKILL.md", """
            ---
            name: release-risk-review
            description: 按 P0/P1 分类整理发布风险。
            ---
            ## 发布风险检查

            检查回滚记录、灰度阈值和通知负责人，并按优先级汇总。

            - 参考[风险等级](references/risk-levels.md)。
            - 没有审批时不执行发布或回滚。
            """), textFile("references/risk-levels.md", "## 风险等级\n\n- **P0** 阻断发布\n- **P1** 需明确跟进人和时限\n")));

    private Summary summary(SkillPackage pkg, boolean enabled, boolean system) {
        return new Summary(pkg.id(), pkg.revision(), pkg.name(), pkg.document().description(), pkg.slug(), pkg.tags(), enabled, system);
    }

    // Seed once per empty namespace. A concurrent reader may have won the insert or disabled an example.
    private String seed(String kind, String id, Object head, int revision, Object body) {
        if (store.compareAndSet(kind, id, null, head, String.valueOf(revision), body)) return store.encode(head);
        return store.get(kind, id);
    }

    public Catalog catalog() {
        var plugins = new HashMap<>(store.entries(PLUGINS));
        var skills = new HashMap<>(store.entries(SKILLS));
        defaults.forEach((id, head) -> plugins.compute(id, (key, raw) -> {
            var current = store.decode(raw, Head.class);
            var manifest = head.manifest();
            if (current == null) return seed(PLUGINS, id, head, manifest.revision(), manifest);
            // A new bundled command must not reset an installation's enable switch or replace a user plugin.
            if (!current.system() || current.manifest().revision() >= manifest.revision()) return raw;
            var upgraded = new Head(manifest, current.enabled(), true);
            return store.compareAndSet(PLUGINS, id, raw, upgraded, String.valueOf(manifest.revision()), manifest)
                    ? store.encode(upgraded) : store.get(PLUGINS, id);
        }));
        skills.computeIfAbsent(RELEASE, key -> seed(SKILLS, key, summary(EXAMPLE, true, true), 1, EXAMPLE));
        return new Catalog(plugins.values().stream().map(value -> store.decode(value, Head.class))
                .sorted(Comparator.comparing(item -> item.manifest().name())).toList(),
                skills.values().stream().map(value -> store.decode(value, Summary.class))
                        .sorted(Comparator.comparing(Summary::name)).toList(), mcp.list());
    }

    private void commit(String kind, String id, String previous, Object head, Object version, Object content) {
        if (!store.compareAndSet(kind, id, previous, head, version == null ? null : version.toString(), content)) {
            throw conflict();
        }
    }

    public Summary publish(SkillPackage draft) {
        String id = draft.id();
        if (id == null || !id.matches("[\\w.-]{1,128}") || RELEASE.equals(id) || "risk-check".equals(id)) {
            throw new IllegalArgumentException("Skill 标识无效。");
        }
        String raw = store.get(SKILLS, id);
        Summary old = store.decode(raw, Summary.class);
        if ((old == null ? 0 : old.revision()) != draft.revision()) throw conflict();
        var next = new SkillPackage(id, draft.revision() + 1, draft.name(), draft.slug(), draft.tags(), draft.files());
        var head = summary(next, old == null || old.enabled(), false);
        commit(SKILLS, id, raw, head, next.revision(), next);
        return head;
    }

    public Head publish(PluginManifest draft) {
        String id = draft.id();
        if (id == null || !id.matches("plugin:[\\w.-]{1,128}")) throw new IllegalArgumentException("插件标识无效。");
        String raw = store.get(PLUGINS, id);
        Head old = store.decode(raw, Head.class);
        if ((old == null ? 0 : old.manifest().revision()) != draft.revision()) throw conflict();
        var next = draft.publish(resource -> {
            if ("mcp".equals(resource.type())) return mcp.available(resource);
            Summary skill = skill(resource.target());
            return skill != null && skill.enabled() && skill.revision() >= resource.revision();
        });
        Head head = new Head(next, old == null || old.enabled(), false);
        commit(PLUGINS, id, raw, head, next.revision(), next);
        return head;
    }

    public SkillPackage version(String id, int revision) {
        if (skill(id) == null) throw missing();
        return readVersion(id, revision);
    }

    private SkillPackage readVersion(String id, int revision) {
        String raw = store.get(SKILLS + ":" + id, String.valueOf(revision));
        if (raw == null && RELEASE.equals(id) && revision == 1) return EXAMPLE;
        if (raw == null) throw missing();
        return store.decode(raw, SkillPackage.class);
    }

    /** Null means removal. Historical versions stay immutable, but are no longer addressable. */
    public void change(String kind, String id, int revision, Boolean enabled) {
        if ("mcp".equals(kind)) {
            mcp.change(id, revision, enabled);
            return;
        }
        if (!PLUGINS.equals(kind) && !SKILLS.equals(kind)) throw missing();
        String raw = store.get(kind, id);
        if (raw == null) throw missing();
        boolean system;
        Object next;
        if (SKILLS.equals(kind)) {
            var old = store.decode(raw, Summary.class);
            if (old.revision() != revision) throw conflict();
            system = old.system();
            next = enabled == null ? null : old.enabled(enabled);
        } else {
            Head old = store.decode(raw, Head.class);
            if (old.manifest().revision() != revision) throw conflict();
            system = old.system();
            next = enabled == null ? null : new Head(old.manifest(), enabled, system);
        }
        if (system && next == null) throw new IllegalArgumentException("系统资源只能停用。");
        commit(kind, id, raw, next, null, null);
    }

    private Summary skill(String id) {
        Summary item = store.decode(store.get(SKILLS, id), Summary.class);
        return item == null && RELEASE.equals(id) ? summary(EXAMPLE, true, true) : item;
    }

    private IllegalArgumentException unavailable() {
        return new IllegalArgumentException("插件、命令或资源版本已变化或已停用，请刷新后重新选择。");
    }

    /** Resolve only declarative, server-validated commands. Direct Skill references track the current head.
     * A published plugin pins its specific Skill version until the plugin itself is republished. */
    public Resource resolve(String pluginId, int revision, String commandId, String kind) {
        if (pluginId.startsWith("mcp:")) {
            if (!"choose".equals(commandId) || !"intent".equals(kind)) throw unavailable();
            return new Resource("mcp", pluginId.substring(4), revision);
        }
        if (pluginId.startsWith("skill:")) {
            Summary current = skill(pluginId.substring(6));
            if (!"use".equals(commandId) || !"reference".equals(kind) || current == null
                    || !current.enabled() || current.revision() != revision) throw unavailable();
            return new Resource("skill", current.id(), revision);
        }
        Head head = store.decode(store.get(PLUGINS, pluginId), Head.class);
        if (head == null) head = defaults.get(pluginId);
        if (head == null || !head.enabled() || head.manifest().revision() != revision) throw unavailable();
        var plugin = head.manifest();
        var command = plugin.commands().stream().filter(c -> c.id().equals(commandId)).findFirst().orElseThrow(this::unavailable);
        if (!("reference".equals(kind) && "reference".equals(command.submit()))
                && !("intent".equals(kind) && "prepare".equals(command.submit()))) throw unavailable();
        return plugin.resources().get(command.resource());
    }

    public String instructions(Resource resource) {
        Summary head = skill(resource.target());
        if (head == null || !head.enabled() || head.revision() < resource.revision()) throw unavailable();
        try {
            return readVersion(head.id(), resource.revision()).document().instructions();
        } catch (org.springframework.web.server.ResponseStatusException error) {
            throw unavailable();
        }
    }

    public McpRegistry.Selection selectedTool(Resource resource, Object args) {
        return mcp.select(resource, args);
    }

    public boolean defaultMcpDisabled() {
        return mcp.defaultDisabled();
    }

    public boolean accept(String thread, String submission) {
        return store.accept(thread, submission);
    }
}
