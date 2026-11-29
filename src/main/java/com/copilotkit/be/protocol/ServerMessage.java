package com.copilotkit.be.protocol;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.Map;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ServerMessage(Boolean isCompleted, String event, Message message, String error, String runId, String turnId) {

    public ServerMessage(Boolean isCompleted, String event, Message message, String error) {
        this(isCompleted, event, message, error, null, null);
    }

    public ServerMessage forRun(String runId, String turnId) {
        return new ServerMessage(isCompleted, event, message, error, runId, turnId);
    }

    public static ServerMessage runStarted() {
        return new ServerMessage(false, "run_started", null, null);
    }

    public static ServerMessage streamingStarted(String messageId) {
        return new ServerMessage(false, "streaming_started", new Message(messageId, null, null, null), null);
    }

    public static ServerMessage streaming(String messageId, String content) {
        return new ServerMessage(false, "streaming", new Message(messageId, content, null, null), null);
    }

    public static ServerMessage streamingCompleted(String messageId) {
        return new ServerMessage(false, "streaming_completed", new Message(messageId, null, null, null), null);
    }

    public static ServerMessage thinkingStarted(String messageId) {
        return new ServerMessage(false, "thinking_started", new Message(messageId, null, null, null), null);
    }

    public static ServerMessage thinkingDelta(String messageId, String content) {
        return new ServerMessage(false, "thinking_delta", new Message(messageId, content, null, null), null);
    }

    public static ServerMessage thinkingCompleted(String messageId) {
        return new ServerMessage(false, "thinking_completed", new Message(messageId, null, null, null), null);
    }

    public static ServerMessage functionCall(String name, Map<String, Object> arguments) {
        return new ServerMessage(false, "function_call", new Message(null, null, name, arguments), null);
    }

    public static ServerMessage functionCall(String id, String name, Map<String, Object> arguments) {
        return functionCall(id, name, arguments, "frontend");
    }

    public static ServerMessage functionCall(String id, String name, Map<String, Object> arguments, String source) {
        return workflow("function_call", id, name, arguments, null, source, "requested", null);
    }

    public static ServerMessage toolStarted(String id, String name, String source) {
        return workflow("tool_started", id, name, null, null, source, "running", null);
    }

    public static ServerMessage toolResult(String id, String name, String content, String source, boolean failed) {
        return workflow("tool_result", id, name, null, content, source, failed ? "failed" : "completed", null);
    }

    public static ServerMessage toolFailed(String id, String name, String source, String content) {
        return workflow("tool_failed", id, name, null, content, source, "failed", null);
    }

    public static ServerMessage mcpStarted(String id, String name, String parentToolCallId, Map<String, Object> input) {
        return workflow("mcp_started", id, name, input, null, "mcp", "running", parentToolCallId);
    }

    public static ServerMessage mcpResult(String id, String name, String parentToolCallId, String content, boolean failed) {
        return workflow("mcp_result", id, name, null, content, "mcp", failed ? "failed" : "completed", parentToolCallId);
    }

    private static ServerMessage workflow(String event, String id, String name, Map<String, Object> arguments,
                                          String content, String source, String status, String parentToolCallId) {
        return new ServerMessage(false, event, new Message(id, content, name, arguments, source, status, parentToolCallId), null);
    }

    public static ServerMessage mcpApp(String id, String name, String resourceUri,
                                       JsonNode toolInput, JsonNode result) {
        return new ServerMessage(false, "mcp_app", new Message(id, null, name, Map.of(
                "resourceUri", resourceUri,
                "toolInput", toolInput,
                "result", result
        )), null);
    }

    public static ServerMessage completed() {
        return new ServerMessage(true, "completed", null, null);
    }

    public static ServerMessage error(String error) {
        return new ServerMessage(true, "error", null, error);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Message(String id, String content, String name, Map<String, Object> arguments,
                          String source, String status, String parentToolCallId) {
        public Message(String id, String content, String name, Map<String, Object> arguments) {
            this(id, content, name, arguments, null, null, null);
        }
    }
}
