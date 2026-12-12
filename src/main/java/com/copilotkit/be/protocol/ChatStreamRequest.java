package com.copilotkit.be.protocol;

import jakarta.validation.constraints.NotBlank;

import java.util.List;
import java.util.Map;

public record ChatStreamRequest(
        @NotBlank String threadId,
        @NotBlank String message,
        Map<String, Object> context,
        List<UiToolDefinition> tools,
        String runId,
        String turnId,
        String submissionId,
        List<Map<String, Object>> parts
) {
    public ChatStreamRequest(String threadId, String message, Map<String, Object> context,
                             List<UiToolDefinition> tools, String runId, String turnId) {
        this(threadId, message, context, tools, runId, turnId, null, null);
    }

    public ChatStreamRequest(String threadId, String message, Map<String, Object> context, List<UiToolDefinition> tools) {
        this(threadId, message, context, tools, null, null);
    }
}
