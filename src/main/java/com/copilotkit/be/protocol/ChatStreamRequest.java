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
        String turnId
) {
    public ChatStreamRequest(String threadId, String message, Map<String, Object> context, List<UiToolDefinition> tools) {
        this(threadId, message, context, tools, null, null);
    }
}
