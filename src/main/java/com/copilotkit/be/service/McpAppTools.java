package com.copilotkit.be.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class McpAppTools {
    private static final Logger log = LoggerFactory.getLogger(McpAppTools.class);

    private McpAppTools() {
    }

    static McpSyncClient connect(String url) {
        if (url.isBlank()) return null;

        McpSyncClient client = null;
        try {
            URI uri = URI.create(url);
            String origin = uri.getScheme() + "://" + uri.getRawAuthority();
            String endpoint = uri.getRawPath();
            var transport = HttpClientStreamableHttpTransport.builder(origin)
                    .endpoint(endpoint == null || endpoint.isEmpty() ? "/mcp" : endpoint)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
            client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(5)).build();
            client.initialize();
            return client;
        } catch (RuntimeException exception) {
            if (client != null) client.close();
            log.warn("MCP server unavailable. Continuing without MCP tools.", exception);
            return null;
        }
    }

    static List<McpSchema.Tool> listModelTools(McpSyncClient client) {
        if (client.getServerCapabilities().tools() == null) return List.of();

        List<McpSchema.Tool> tools = new ArrayList<>();
        String cursor = null;
        do {
            var page = client.listTools(cursor);
            for (var tool : page.tools()) {
                if (!(ui(tool).get("visibility") instanceof List<?> visibility) || visibility.contains("model")) {
                    tools.add(tool);
                }
            }
            cursor = page.nextCursor();
        } while (cursor != null);
        return tools;
    }

    static ObjectNode toJsonObject(ObjectMapper mapper, Object value) throws IOException {
        // The application mapper writes Long values as strings. MCP schema bounds must stay numeric.
        return (ObjectNode) mapper.readTree(McpJsonDefaults.getMapper().writeValueAsString(value));
    }

    static String resourceUri(McpSchema.Tool tool) {
        return ui(tool).get("resourceUri") instanceof String uri && uri.startsWith("ui://") ? uri : null;
    }

    private static Map<?, ?> ui(McpSchema.Tool tool) {
        return tool.meta() != null && tool.meta().get("ui") instanceof Map<?, ?> ui ? ui : Map.of();
    }
}
