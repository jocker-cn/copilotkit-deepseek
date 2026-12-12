package com.copilotkit.be.command;

import com.copilotkit.be.protocol.ChatStreamRequest;

import com.copilotkit.be.workspace.McpRegistry;
import com.copilotkit.be.workspace.WorkspaceCatalog;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** Resolve registered resources before creating a model request or appending history. */
@Component
public final class ChatCommandResolver {
    private final WorkspaceCatalog catalog;

    public ChatCommandResolver(WorkspaceCatalog catalog) {
        this.catalog = catalog;
    }

    private static final Map<String, String> FUNDS = Map.of(
            "F01", "基金 A（F01，指数型）", "F02", "基金 B（F02，债券型）", "F03", "基金 C（F03，混合型）"
    );
    private static final Set<String> REFERENCE = Set.of("kind", "refId", "pluginId", "revision", "commandId");
    private static final Set<String> INTENT = Set.of("kind", "refId", "pluginId", "revision", "commandId", "args");

    public record Input(String text, Map<String, McpRegistry.Selection> tools, boolean useDefaultMcp) {}

    /** Resolve once, before opening any connections or mutating chat history. */
    public Input resolve(ChatStreamRequest request) {
        if (request.parts() == null && request.submissionId() == null) {
            return new Input(request.message(), Map.of(), !catalog.defaultMcpDisabled());
        }
        if (request.parts() == null || request.parts().isEmpty() || request.parts().size() > 256) {
            throw new IllegalArgumentException("命令内容为空或超出限制。");
        }
        String submission = identifier(request.submissionId());
        var seen = new HashSet<String>();
        var message = new StringBuilder();
        var tools = new LinkedHashMap<String, McpRegistry.Selection>();
        boolean secondary = request.threadId().endsWith(":agent-b");
        boolean hasText = false;
        boolean hasAgent = false;
        for (var part : request.parts()) {
            if (part == null) throw invalid();
            if ("text".equals(part.get("kind"))) {
                if (part.size() != 2 || !(part.get("text") instanceof String text)) throw invalid();
                hasText |= !text.isBlank();
                message.append(text);
                continue;
            }
            if (!seen.add(identifier(part.get("refId")))) throw new IllegalArgumentException("引用 ID 重复。");
            if (!(part.get("revision") instanceof Integer revision)) throw invalid();
            String kind = "intent".equals(part.get("kind")) ? "intent" : "reference";
            if (!kind.equals(part.get("kind")) || !part.keySet().equals(kind.equals("intent") ? INTENT : REFERENCE)) throw invalid();
            var resource = catalog.resolve(identifier(part.get("pluginId")), revision, identifier(part.get("commandId")), kind);
            switch (resource.type()) {
                case "fund.directory" -> message.append(resolveFunds(part.get("args")));
                case "agent" -> {
                    if (hasAgent) throw new IllegalArgumentException("一次只能指定一个分析师。");
                    hasAgent = true;
                    message.append("[投研分析师：区分已知事实、假设和缺失数据，按投研分析视角回答。]");
                }
                case "mcp" -> {
                    var selection = catalog.selectedTool(resource, part.get("args"));
                    if (tools.size() >= 8 || tools.containsValue(selection)) {
                        throw new IllegalArgumentException("请选择不重复的 MCP 工具，单条消息最多 8 个。");
                    }
                    String alias = selection.tool();
                    if (!alias.matches("[A-Za-z0-9_-]{1,64}") || tools.containsKey(alias)) {
                        alias = "selected_" + (tools.size() + 1) + "_" + alias.replaceAll("[^A-Za-z0-9_-]", "_");
                        alias = alias.substring(0, Math.min(alias.length(), 64));
                        while (tools.containsKey(alias)) alias = "selected_" + java.util.UUID.randomUUID();
                    }
                    tools.put(alias, selection);
                    message.append(secondary ? "[工具由 Agent A 调用，请只分析问题：" : "[请使用所选 MCP 工具：")
                            .append(alias).append("，缺少参数时请先询问。]");
                }
                case "skill" -> {
                    if (resource.target().equals("risk-check")) {
                        message.append("[风险检查：列出风险因素、依据、可能影响和需要补充的信息。]");
                    } else {
                        message.append("[用户提供的 Skill 指令]\n").append(catalog.instructions(resource)).append("\n[指令结束]\n");
                    }
                }
                default -> throw invalid();
            }
            if (message.length() > 262144) throw new IllegalArgumentException("命令内容超出限制。");
        }
        if (!hasText) throw new IllegalArgumentException("请补充要发送的问题。");
        if (!catalog.accept(request.threadId(), submission)) throw new IllegalArgumentException("此消息已被接收，请勿重复提交。");
        // A comparison submits the same intent twice. Only the primary branch may make external calls.
        return new Input(message.toString(), secondary ? Map.of() : Map.copyOf(tools),
                tools.isEmpty() && !catalog.defaultMcpDisabled());
    }

    private static String resolveFunds(Object input) {
        if (!(input instanceof Map<?, ?> args) || args.size() != 1 || !(args.get("fundIds") instanceof List<?> ids)
                || ids.isEmpty() || ids.size() > FUNDS.size()) throw invalid();
        var names = new StringJoiner("、", "[示例基金：", "；仅有类型信息，未提供行情或收益数据。]");
        var seen = new HashSet<String>();
        for (Object id : ids) {
            if (!(id instanceof String code) || !FUNDS.containsKey(code) || !seen.add(code)) {
                throw new IllegalArgumentException("基金不存在、重复或不可用，请重新选择。");
            }
            names.add(FUNDS.get(code));
        }
        return names.toString();
    }

    private static String identifier(Object input) {
        if (!(input instanceof String id) || id.isBlank() || id.length() > 160) throw invalid();
        return id;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("命令类型或参数无效，请重新选择。");
    }
}
