package com.copilotkit.be.workspace;

import com.copilotkit.be.command.ChatCommandResolver;
import com.copilotkit.be.protocol.ChatStreamRequest;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class WorkspaceCatalogTest {
    private final TestStore store = new TestStore();
    private final McpRegistry mcp = new McpRegistry(store, "", "");
    private final WorkspaceCatalog catalog = new WorkspaceCatalog(store, mcp);

    WorkspaceCatalogTest() throws IOException {}

    private static SkillPackage.File file(String name, String text) {
        return new SkillPackage.File(name, text.getBytes(StandardCharsets.UTF_8));
    }

    private static SkillPackage draft(int expected, String guide) {
        return new SkillPackage("qa", expected, "检查流程", "qa", List.of("测试"), List.of(
                file("SKILL.md", "---\nname: qa\ndescription: Run QA\n---\n## Test\n[guide](references/guide.md)"),
                file("references/guide.md", guide), file("assets/file.txt", "ignored")));
    }

    private static PluginManifest plugin(PluginManifest.Resource resource, String select, String submit) {
        return new PluginManifest("plugin:test", 0, "My plugin", "", null, Map.of("resource", resource),
                List.of(new PluginManifest.Command("use", "Check", null, null, null, "resource", select, submit, null, null)));
    }

    @Test
    void upgradesBundledServiceCommandsWithoutReenablingOrReplacingOldVersions() {
        var old = new PluginManifest("services", 1, "old", "", null, Map.of(), List.of());
        store.compareAndSet("plugins", "services", null, new PluginManifest.Head(old, false, true), "1", old);
        var head = catalog.catalog().plugins().stream().filter(p -> p.manifest().id().equals("services")).findFirst().orElseThrow();
        assertFalse(head.enabled());
        assertTrue(head.system());
        assertEquals(2, head.manifest().revision());
        assertEquals("workspace-tools", head.manifest().resources().get("tools").target());
        assertEquals(old, store.decode(store.get("plugins:services", "1"), PluginManifest.class));
        assertEquals(head.manifest(), store.decode(store.get("plugins:services", "2"), PluginManifest.class));
        assertTrue(catalog.catalog().plugins().contains(head));
    }

    @Test
    void versionsAreImmutableAndDependencyDeactivationInvalidatesCalls() {
        var skill = catalog.publish(draft(0, "first guide"));
        var ref = new PluginManifest.Resource("skill", skill.id(), skill.revision());
        var installed = catalog.publish(plugin(ref, "reference", "reference")).manifest();
        assertEquals(1, installed.revision());
        catalog.publish(draft(1, "second guide"));
        assertEquals(2, catalog.catalog().skills().stream().filter(s -> !s.system()).findFirst().orElseThrow().revision());
        assertThrows(ResponseStatusException.class, () -> catalog.publish(draft(1, "stale")));
        assertThrows(IllegalArgumentException.class, () -> catalog.resolve("skill:qa", 1, "use", "reference"));
        var pinned = catalog.resolve(installed.id(), 1, "use", "reference");
        assertTrue(catalog.instructions(pinned).contains("first guide"));
        assertFalse(catalog.instructions(pinned).contains("ignored"));
        assertTrue(catalog.instructions(catalog.resolve("skill:qa", 2, "use", "reference")).contains("second guide"));
        assertEquals("qa", catalog.version("qa", 1).slug());
        catalog.change("skills", "qa", 2, false);
        assertThrows(IllegalArgumentException.class, () -> catalog.instructions(pinned));
        catalog.change("skills", "qa", 2, true);
        catalog.change("plugins", installed.id(), 1, false);
        assertThrows(IllegalArgumentException.class, () -> catalog.resolve(installed.id(), 1, "use", "reference"));
        catalog.change("skills", "qa", 2, null);
        assertThrows(ResponseStatusException.class, () -> catalog.version("qa", 1));
        assertThrows(ResponseStatusException.class, () -> catalog.publish(draft(0, "overwrite a pinned id")));
    }

    @Test
    void rejectsMissingReferencesUnsafeFilesAndUnknownOrIncompatibleProviders() {
        var valid = draft(0, "ok");
        for (var extra : List.of(file("../escape", "x"), file("skill.MD", "x"), file("references/../escape", "x"),
                file("assets/a", "x"), file("con", "x"), file("references/guide.md", "\u0000".repeat(2097153)))) {
            var bad = new SkillPackage("qa", 0, "name", "qa", List.of(), List.of(valid.files().getFirst(), extra));
            assertThrows(IllegalArgumentException.class, () -> catalog.publish(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> catalog.publish(
                plugin(new PluginManifest.Resource("skill", "missing", 1), "reference", "reference")));
        assertThrows(IllegalArgumentException.class, () -> catalog.publish(
                plugin(new PluginManifest.Resource("mcp", "https://not-registered.invalid", 1), "picker", "prepare")));
        assertThrows(IllegalArgumentException.class, () -> catalog.publish(
                plugin(new PluginManifest.Resource("agent", "research-analyst", 2), "picker", "prepare")));
        assertThrows(IllegalArgumentException.class, () -> catalog.publish(
                plugin(new PluginManifest.Resource("unknown", "unknown", 1), "reference", "text")));
        assertThrows(IllegalArgumentException.class, () -> catalog.change("plugins", catalog.catalog().plugins().getFirst().manifest().id(),
                catalog.catalog().plugins().getFirst().manifest().revision(), null));
    }

    @Test
    void blocksUnapprovedAddressesAndChecksToolIdentityOnBothBranches() throws Exception {
        String endpoint = "http://127.0.0.1:57351/mcp";
        McpRegistry registry = new McpRegistry(store, "", endpoint);
        for (String invalid : List.of("https://127.0.0.1/mcp", "https://[::1]/mcp", endpoint + "/different",
                "file:///tmp/mcp", "https://user:pw@example.com/mcp", "https://example.com/mcp?key=x",
                "https://10.1.1.1/mcp", "https://169.254.169.254/mcp", "https://[fc00::123]/mcp")) {
            assertThrows(IllegalArgumentException.class, () -> registry.validateEndpoint(invalid));
        }
        assertEquals(endpoint, registry.validateEndpoint(endpoint));
        var tool = new McpRegistry.Tool("clock", "time", "get time");
        store.insert("mcp", "time", new McpRegistry.Entry("time", 2, "time", "", endpoint, List.of(tool), true, false));
        var resource = new PluginManifest.Resource("mcp", "time", 2);
        assertFalse(registry.select(resource, Map.of("toolName", "clock")).builtIn());
        var sameServer = new McpRegistry(store, endpoint, "");
        assertTrue(sameServer.select(resource, Map.of("toolName", "clock")).builtIn());
        assertThrows(IllegalArgumentException.class, () -> registry.select(resource, Map.of("toolName", "hidden")));
        assertThrows(IllegalArgumentException.class, () -> registry.select(resource, Map.of("toolName", "clock", "url", endpoint)));
        var current = new WorkspaceCatalog(store, registry);
        current.publish(plugin(resource, "picker", "prepare"));
        var resolver = new ChatCommandResolver(current);
        var parts = List.<Map<String, Object>>of(
                Map.of("kind", "intent", "pluginId", "plugin:test", "revision", 1, "commandId", "use",
                        "refId", "ref", "args", Map.of("toolName", "clock")),
                Map.of("kind", "text", "text", "现在几点"));
        for (String agent : List.of("agent-a", "agent-b")) {
            var input = resolver.resolve(new ChatStreamRequest("thread:" + agent, "time", null, List.of(), "run", "turn", "s", parts));
            assertEquals(agent.equals("agent-a"), input.tools().containsKey("clock"));
            assertFalse(input.useDefaultMcp());
            assertFalse(input.text().contains(endpoint));
        }
        registry.change("time", 2, false);
        assertThrows(IllegalArgumentException.class, () -> registry.select(resource, Map.of("toolName", "clock")));
    }

    @Test
    void snapshotsRejectStaleTabsAndAreSeparateFromThreadMessages() {
        var sessions = new WorkspaceSessions(store);
        var first = sessions.list().getFirst();
        var second = sessions.create();
        sessions.rename(first.id(), new WorkspaceSessions.Title("renamed"));
        var input = new WorkspaceSessions.Transcript(0, List.of(
                Map.of("id", "a", "role", "user", "content", "hello", "commandDraft", List.of(Map.of("kind", "ref")))));
        sessions.save(first.id(), input);
        assertEquals("renamed", sessions.session(first.id()).title());
        assertThrows(ResponseStatusException.class, () -> sessions.save(first.id(), input));
        assertEquals(input.messages(), sessions.history(first.id()).messages());
        assertTrue(sessions.history(second.id()).messages().isEmpty());
    }
}
