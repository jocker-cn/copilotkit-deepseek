package com.copilotkit.be.service;

import com.copilotkit.be.command.ChatCommandResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.*;

/** One run owns each connection and routes the model's tool name back to its original server. */
final class McpToolSession implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(McpToolSession.class);
    record Bound(McpSyncClient client, McpSchema.Tool tool, boolean builtIn) {}
    private final Map<String, McpSyncClient> clients = new HashMap<>();
    private final Map<String, List<McpSchema.Tool>> catalogs = new HashMap<>();
    private final Map<String, Bound> tools = new LinkedHashMap<>();

    void open(ChatCommandResolver.Input input, String defaultUrl) {
        if (input.useDefaultMcp() && !defaultUrl.isBlank()) {
            try {
                for (var tool : discover(defaultUrl)) {
                    tools.putIfAbsent(tool.name(), new Bound(clients.get(defaultUrl), tool, true));
                }
            } catch (RuntimeException error) {
                log.warn("Default MCP unavailable. Continuing without default tools.");
            }
        }
        input.tools().forEach((alias, selection) -> {
            var offered = discover(selection.endpoint());
            var tool = offered.stream().filter(t -> t.name().equals(selection.tool())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("所选 MCP 工具已不可用，请重新选择。"));
            tools.put(alias, new Bound(clients.get(selection.endpoint()), tool, selection.builtIn()));
        });
    }

    private List<McpSchema.Tool> discover(String url) {
        return catalogs.computeIfAbsent(url, endpoint -> {
            var client = McpAppTools.connect(endpoint);
            if (client == null) throw new IllegalArgumentException("无法连接所选 MCP 服务，请在服务库中测试连接。");
            clients.put(endpoint, client);
            return McpAppTools.listModelTools(client);
        });
    }

    Map<String, Bound> register(ObjectNode body, ObjectMapper mapper, boolean explicit) throws IOException {
        if (tools.isEmpty()) return Map.of();
        var definitions = body.withArray("tools");
        Map<String, Bound> registered = new LinkedHashMap<>();
        for (var entry : tools.entrySet()) {
            String name = entry.getKey();
            var tool = entry.getValue().tool();
            if (definitions.valueStream().anyMatch(item -> name.equals(item.path("function").path("name").asText()))) {
                if (explicit) throw new IllegalArgumentException("所选 MCP 工具与已有工具重名。");
                continue;
            }
            ObjectNode function = definitions.addObject().put("type", "function").putObject("function");
            function.put("name", name);
            function.put("description", tool.description());
            function.set("parameters", McpAppTools.toJsonObject(mapper, tool.inputSchema()));
            registered.put(name, entry.getValue());
        }
        if (!registered.isEmpty()) body.put("tool_choice", "auto");
        else if (definitions.isEmpty()) body.remove("tools");
        return registered;
    }

    @Override
    public void close() {
        for (var client : clients.values()) {
            try { client.close(); }
            catch (RuntimeException error) { log.warn("MCP client failed to close.", error); }
        }
    }
}
