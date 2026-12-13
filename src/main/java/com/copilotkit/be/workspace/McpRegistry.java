package com.copilotkit.be.workspace;

import com.copilotkit.be.service.McpAppTools;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.*;
import java.util.stream.Collectors;

import static com.copilotkit.be.workspace.WorkspaceErrors.conflict;
import static com.copilotkit.be.workspace.WorkspaceErrors.missing;

/** An MCP service owns its endpoint and tool allowlist. A plugin stores only its id and revision. */
@Service
public class McpRegistry {
    public record Tool(String name, String title, String description) {}
    public record Entry(String id, int revision, String name, String description, String url, List<Tool> tools,
                        boolean enabled, boolean system) {}
    public record Publication(String id, int revision, String name, String description, String url, List<String> tools) {}
    public record Selection(String endpoint, String tool, boolean builtIn) {}

    private static final String GROUP = "mcp";
    public static final String DEFAULT_ID = "workspace-tools";
    private static final Entry DEFAULT = new Entry(DEFAULT_ID, 1, "工作区工具", "使用工作区预先配置的 MCP 服务。",
            "", List.of(), true, true);
    private final WorkspaceStore store;
    private final String defaultUrl;
    private final Set<String> trusted;

    public McpRegistry(WorkspaceStore store, @Value("${copilot.mcp.url:}") String defaultUrl,
                       @Value("${copilot.mcp.allowed-urls:}") String allowed) {
        this.store = store;
        this.defaultUrl = defaultUrl.strip();
        this.trusted = Arrays.stream(allowed.split(",")).map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
        if (!this.defaultUrl.isEmpty()) trusted.add(this.defaultUrl);
    }

    public List<Entry> list() {
        var entries = new HashMap<>(store.entries(GROUP));
        entries.putIfAbsent(DEFAULT_ID, store.encode(DEFAULT));
        return entries.values().stream().map(v -> store.decode(v, Entry.class)).sorted(Comparator.comparing(Entry::name)).toList();
    }

    private Entry current(String id) {
        var entry = store.decode(store.get(GROUP, id), Entry.class);
        return entry == null && DEFAULT_ID.equals(id) ? DEFAULT : entry;
    }

    public boolean defaultDisabled() {
        return !current(DEFAULT_ID).enabled();
    }

    public boolean available(PluginManifest.Resource r) {
        var entry = current(r.target());
        return entry != null && entry.enabled() && (entry.system() && r.revision() == null
                || Objects.equals(r.revision(), entry.revision()));
    }

    public void change(String id, int revision, Boolean enabled) {
        var raw = store.get(GROUP, id);
        Entry old = raw == null && DEFAULT_ID.equals(id) ? DEFAULT : store.decode(raw, Entry.class);
        if (old == null) throw missing();
        if (old.revision() != revision) throw conflict();
        if (enabled == null && old.system()) throw new IllegalArgumentException("系统服务只能停用。");
        Entry next = enabled == null ? null : new Entry(id, revision, old.name(), old.description(), old.url(), old.tools(),
                enabled, old.system());
        if (!store.compareAndSet(GROUP, id, raw, next, null, null)) throw conflict();
    }

    public Entry publish(Publication input) {
        if (input.id() == null || !input.id().matches("[\\w.-]{1,128}") || DEFAULT_ID.equals(input.id())
                || input.name() == null || input.name().isBlank() || input.name().length() > 140
                || input.description() != null && input.description().length() > 500) {
            throw new IllegalArgumentException("请检查 MCP 服务名称和说明。");
        }
        if (input.tools() == null || input.tools().isEmpty() || input.tools().size() > 100) {
            throw new IllegalArgumentException("请选择 1 到 100 个可用工具。");
        }
        var raw = store.get(GROUP, input.id());
        Entry old = store.decode(raw, Entry.class);
        if ((old == null ? 0 : old.revision()) != input.revision()) throw conflict();
        List<Tool> available = discover(input.url());
        var allowed = new HashSet<>(input.tools());
        var selected = available.stream().filter(tool -> allowed.contains(tool.name())).toList();
        if (selected.size() != input.tools().size()) throw new IllegalArgumentException("工具已发生变化，请重新测试连接。");
        var head = new Entry(input.id(), input.revision() + 1, input.name().strip(), Objects.toString(input.description(), ""),
                input.url().strip(), selected, old == null || old.enabled(), false);
        if (!store.compareAndSet(GROUP, head.id(), raw, head, String.valueOf(head.revision()), head)) throw conflict();
        return head;
    }

    public List<Tool> tools(String id, int revision) {
        Entry entry = current(id);
        if (entry == null || !entry.enabled() || entry.revision() != revision) throw unavailable();
        if (entry.system()) return discover(defaultUrl);
        var saved = entry.tools().stream().map(Tool::name).collect(Collectors.toSet());
        return discover(entry.url()).stream().filter(tool -> saved.contains(tool.name())).toList();
    }

    public List<Tool> discover(String url) {
        String endpoint = validateEndpoint(url);
        try (var client = McpAppTools.connect(endpoint)) {
            if (client == null) throw new IllegalStateException();
            var names = new HashSet<String>();
            List<Tool> tools = new ArrayList<>();
            for (var tool : McpAppTools.listModelTools(client)) {
                if (!tool.name().matches("[\\w.-]{1,128}") || !names.add(tool.name())) continue;
                var title = tool.title() == null || tool.title().isBlank() ? tool.name() : tool.title();
                tools.add(new Tool(tool.name(), title, Objects.toString(tool.description(), "")));
            }
            return tools;
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("连接 MCP 服务失败，请确认地址可访问且支持免认证 Streamable HTTP。");
        }
    }

    public Selection select(PluginManifest.Resource resource, Object args) {
        if (!(args instanceof Map<?, ?> values) || values.size() != 1 || !(values.get("toolName") instanceof String tool)
                || !tool.matches("[\\w.-]{1,128}")) throw unavailable();
        Entry entry = current(resource.target());
        if (entry == null || !entry.enabled() || !Objects.equals(entry.revision(), resource.revision())
                || !entry.system() && entry.tools().stream().noneMatch(item -> tool.equals(item.name()))) throw unavailable();
        String endpoint = validateEndpoint(entry.system() ? defaultUrl : entry.url());
        // The app resource proxy serves this exact endpoint, including user registrations of the same server.
        return new Selection(endpoint, tool, endpoint.equals(defaultUrl));
    }

    private static IllegalArgumentException unavailable() {
        return new IllegalArgumentException("MCP 服务或工具已变化，请刷新后重新选择。");
    }

    // Recheck on discovery and dispatch. Only an operator can authorize a specific private or HTTP endpoint.
    String validateEndpoint(String value) {
        if (value == null || value.isBlank() || value.length() > 2048) throw new IllegalArgumentException("请填写 MCP 服务地址。");
        String url = value.strip();
        URI uri;
        try { uri = URI.create(url); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("MCP 地址格式无效。"); }
        if (uri.getHost() == null || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))
                || uri.getRawUserInfo() != null || uri.getRawFragment() != null || uri.getRawQuery() != null
                || uri.getRawPath().startsWith("//") || !uri.normalize().equals(uri)) {
            throw new IllegalArgumentException("地址须为完整的 HTTP(S) 端点，请移除凭据、查询参数和片段。");
        }
        if (trusted.contains(url)) return url;
        if (!"https".equals(uri.getScheme()) || uri.getPort() != -1 && uri.getPort() != 443) throw restricted();
        try {
            for (var address : InetAddress.getAllByName(uri.getHost())) {
                if (!publicAddress(address)) throw restricted();
            }
        } catch (UnknownHostException invalid) {
            throw new IllegalArgumentException("无法解析 MCP 服务地址。");
        }
        return url;
    }

    private static boolean publicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        int first = bytes[0] & 255, second = bytes[1] & 255;
        if (bytes.length == 16) return (first & 0xe0) == 0x20 && !(first == 32 && second == 2);
        return first > 0 && first < 224 && !(first == 100 && second >= 64 && second <= 127)
                && !(first == 198 && (second == 18 || second == 19)) && !(first == 192 && second == 0);
    }

    private static IllegalArgumentException restricted() {
        return new IllegalArgumentException("请使用公网 HTTPS 地址。内网、本机或自定义端口需在后端 copilot.mcp.allowed-urls 中配置完整端点。");
    }
}
