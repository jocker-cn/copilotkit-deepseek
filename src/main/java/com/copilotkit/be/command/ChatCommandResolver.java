package com.copilotkit.be.command;

import com.copilotkit.be.protocol.ChatStreamRequest;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;

/** The single-user workbench has a fixed set of read-only resources. Client labels never grant capabilities. */
public final class ChatCommandResolver {
    private record Target(String plugin, int revision, String command) {}
    private record Submission(String thread, String id) {}
    private enum Resource { RISK_CHECK_V3, FUND_CATALOG, ANALYST_V2, RELEASE_CHECK_V1 }

    private static final Map<Target, Resource> REGISTERED = Map.of(
            new Target("research", 7, "check"), Resource.RISK_CHECK_V3,
            new Target("research", 7, "screen"), Resource.FUND_CATALOG,
            new Target("research", 7, "ask"), Resource.ANALYST_V2,
            new Target("skill:release-skill", 1, "use"), Resource.RELEASE_CHECK_V1
    );
    private static final Map<String, String> FUNDS = Map.of(
            "F01", "基金 A（F01，指数型）", "F02", "基金 B（F02，债券型）", "F03", "基金 C（F03，混合型）"
    );
    private static final Set<String> REFERENCE = Set.of("kind", "refId", "pluginId", "revision", "commandId");
    private static final Set<String> INTENT = Set.of("kind", "refId", "pluginId", "revision", "commandId", "args");
    private final LinkedHashSet<Submission> accepted = new LinkedHashSet<>();

    /** Resolve once, before opening any connections or mutating chat history. */
    public String resolve(ChatStreamRequest request, SessionSkills skills) {
        if (request.parts() == null && request.submissionId() == null) return request.message();
        if (request.parts() == null || request.parts().isEmpty() || request.parts().size() > 256) {
            throw new IllegalArgumentException("命令内容为空或超出限制。");
        }
        var key = new Submission(request.threadId(), identifier(request.submissionId()));
        var seen = new HashSet<String>();
        var message = new StringBuilder();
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
            var target = new Target(identifier(part.get("pluginId")), revision, identifier(part.get("commandId")));
            var resource = REGISTERED.get(target);
            if (resource == null) {
                if (!"reference".equals(part.get("kind")) || !part.keySet().equals(REFERENCE)
                        || !target.command().equals("use") || !target.plugin().startsWith("skill:")) {
                    throw new IllegalArgumentException("服务端不支持该插件或命令版本，请重新选择。");
                }
                String instructions = skills == null ? null : skills.get(target.plugin(), revision);
                if (instructions == null) {
                    throw new IllegalArgumentException("请在插件管理中将此 Skill 版本登记到当前会话。");
                }
                message.append("[用户提供的 Skill 指令]\n").append(instructions).append("\n[指令结束]\n");
                continue;
            }
            if (resource == Resource.FUND_CATALOG) {
                if (!"intent".equals(part.get("kind")) || !part.keySet().equals(INTENT)) throw invalid();
                message.append(resolveFunds(part.get("args")));
                continue;
            }
            if (!"reference".equals(part.get("kind")) || !part.keySet().equals(REFERENCE)) throw invalid();
            switch (resource) {
                case ANALYST_V2 -> {
                    if (hasAgent) throw new IllegalArgumentException("一次只能指定一个分析师。");
                    hasAgent = true;
                    message.append("[投研分析师：区分已知事实、假设和缺失数据，按投研分析视角回答。]");
                }
                case RISK_CHECK_V3 -> message.append("[风险检查：列出风险因素、依据、可能影响和需要补充的信息。]");
                case RELEASE_CHECK_V1 -> message.append("[发布风险检查：检查回滚记录、灰度阈值和通知负责人，按 P0/P1 汇总。]");
            }
        }
        if (!hasText) throw new IllegalArgumentException("请补充要发送的问题。");
        remember(key);
        return message.toString();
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

    // Same lifetime as this in-memory demo. A and B use different thread IDs.
    private synchronized void remember(Submission key) {
        if (!accepted.add(key)) throw new IllegalArgumentException("此消息已被接收，请勿重复提交。");
        if (accepted.size() > 2048) accepted.removeFirst();
    }
}
