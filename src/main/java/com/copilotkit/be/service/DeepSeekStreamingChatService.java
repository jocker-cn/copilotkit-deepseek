package com.copilotkit.be.service;

import com.copilotkit.be.command.ChatCommandResolver;
import com.copilotkit.be.command.SessionSkills;
import com.copilotkit.be.history.ChatHistoryMessage;
import com.copilotkit.be.history.ChatHistoryService;
import com.copilotkit.be.protocol.ChatStreamRequest;
import com.copilotkit.be.protocol.ServerMessage;
import com.copilotkit.be.protocol.UiToolDefinition;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class DeepSeekStreamingChatService {

    private static final Logger log = LoggerFactory.getLogger(DeepSeekStreamingChatService.class);

    private static final String SYSTEM_PROMPT = """
            你是一个全面的能手。
            你可以根据用户意图请求调用前端 UI 工具，但不要假装已经直接操作界面。
            如果当前上下文已经提供了页面状态，优先基于页面状态回答。
            调用工具时必须严格遵守 tools 里声明的 JSON Schema。
            不要发明参数名；如果工具参数是 id/selected，就只能返回 id/selected，不要返回 label/checked。
            回答要简洁。
            """;

    private final ChatHistoryService chatHistoryService;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final String baseUrl;
    private final boolean debugEnabled;
    private final String model;
    private final boolean demoToolEnabled;
    @Value("${copilot.mcp.url:}")
    private String mcpUrl = "";
    private static final String DEMO_TOOL = "demo_calculate_sum";
    private static final int MAX_MODEL_REQUESTS = 3;
    private final ChatCommandResolver commands = new ChatCommandResolver();

    private final AtomicInteger activeStreams = new AtomicInteger();

    public DeepSeekStreamingChatService(
            ChatHistoryService chatHistoryService,
            ObjectMapper objectMapper,
            @Value("${spring.ai.deepseek.api-key}") String apiKey,
            @Value("${spring.ai.deepseek.base-url}") String baseUrl,
            @Value("${copilot.debug.enabled:false}") boolean debugEnabled,
            @Value("${spring.ai.deepseek.chat.model}") String model,
            @Value("${copilot.demo-tool.enabled:false}") boolean demoToolEnabled
    ) {
        this.chatHistoryService = chatHistoryService;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
        this.objectMapper = objectMapper;
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.debugEnabled = debugEnabled;
        this.model = model;
        this.demoToolEnabled = demoToolEnabled;
    }

    public SseEmitter stream(ChatStreamRequest request) {
        return stream(request, null);
    }

    public SseEmitter stream(ChatStreamRequest request, SessionSkills skills) {
        SseEmitter emitter = new SseEmitter(0L);
        String traceId = createTraceId();
        log.info("[CopilotTrace] Stream scheduled. traceId={}, transport=sse, threadId={}",
                traceId, request.threadId());
        Thread.startVirtualThread(() -> streamOnCurrentThread(request, new SseServerMessageSink(emitter, request, traceId), traceId, skills));
        return emitter;
    }

    public void streamToWebSocket(ChatStreamRequest request, WebSocketSession session) {
        String traceId = createTraceId();
        log.info("[CopilotTrace] Stream scheduled. traceId={}, transport=websocket, sessionId={}, threadId={}",
                traceId, session.getId(), request.threadId());
        Thread.startVirtualThread(() -> streamOnCurrentThread(request, new WebSocketServerMessageSink(session, request, traceId), traceId, null));
    }

    private void streamOnCurrentThread(ChatStreamRequest request, ServerMessageSink sink, String traceId, SessionSkills skills) {
        String userInput;
        try {
            userInput = commands.resolve(request, skills);
        } catch (IllegalArgumentException invalid) {
            try {
                sink.send(ServerMessage.runStarted());
                sink.send(ServerMessage.error(invalid.getMessage()));
                sink.complete();
            } catch (IOException error) {
                sink.completeWithError(error);
            }
            return;
        }
        long runStartedAt = System.nanoTime();
        String responseId = "assistant-" + UUID.randomUUID();
        int activeStreamCount = activeStreams.incrementAndGet();
        log.info("[CopilotTrace] Stream task started. traceId={}, threadId={}, virtualThread={}, activeStreams={}",
                traceId, request.threadId(), Thread.currentThread().isVirtual(), activeStreamCount);

        StringBuilder allReasoning = new StringBuilder();
        StringBuilder allAnswers = new StringBuilder();
        List<Map<String, Object>> historyCalls = new ArrayList<>();

        try (McpSyncClient mcp = McpAppTools.connect(mcpUrl)) {
            log.info("[CopilotTrace] Loading chat history. traceId={}, threadId={}", traceId, request.threadId());
            List<ChatHistoryMessage> recentMessages = chatHistoryService.getRecentMessages(request.threadId());
            chatHistoryService.append(request.threadId(), ChatHistoryMessage.user(request.message()));
            log.info("[CopilotTrace] Chat history ready. traceId={}, threadId={}, historyCount={}",
                    traceId, request.threadId(), recentMessages.size());

            sink.send(ServerMessage.runStarted());
            log.info("[CopilotTrace] run_started sent. traceId={}, threadId={}", traceId, request.threadId());

            ObjectNode body = createDeepSeekRequest(request, recentMessages, userInput);
            boolean demo = demoToolEnabled && (request.tools() == null || request.tools().isEmpty());
            if (demo) {
                body.set("tools", createDemoTools());
                body.put("tool_choice", "auto");
                ((ArrayNode) body.get("messages")).add(createMessage("system",
                        "计算数字之和时使用 demo_calculate_sum 工具，收到工具结果后再回答，不要编造工具结果。"));
            }
            Map<String, McpSchema.Tool> mcpTools = addMcpTools(body, mcp);
            for (int round = 0; round < MAX_MODEL_REQUESTS; round++) {
                String assistantMessageId = responseId + "-" + round;
                String reasoningMessageId = assistantMessageId + "-reasoning";
                StringBuilder reasoningContent = new StringBuilder();
                StringBuilder assistantContent = new StringBuilder();
                Map<Integer, StreamingToolCall> streamingToolCalls = new LinkedHashMap<>();
                StreamState streamState = new StreamState();
                String requestJson = writeJson(body);
                if (debugEnabled) {
                    log.info("[CopilotDebug] LLM request payload: {}", writePrettyJson(readJson(requestJson)));
                }
                log.info("[CopilotTrace] LLM request sending. traceId={}, threadId={}, model={}, historyCount={}, requestBytes={}",
                        traceId,
                        request.threadId(),
                        model,
                        recentMessages.size(),
                        requestJson.getBytes(StandardCharsets.UTF_8).length);
                HttpRequest httpRequest = HttpRequest.newBuilder()
                        .uri(URI.create(trimTrailingSlash(baseUrl) + "/chat/completions"))
                        .timeout(Duration.ofMinutes(5))
                        .header("Authorization", "Bearer " + apiKey)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(requestJson, StandardCharsets.UTF_8))
                        .build();

                long httpStartedAt = System.nanoTime();
                HttpResponse<InputStream> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
                log.info("[CopilotTrace] LLM response headers received. traceId={}, threadId={}, status={}, elapsedMs={}",
                        traceId,
                        request.threadId(),
                        response.statusCode(),
                        elapsedMillis(httpStartedAt));
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    String errorBody = readAll(response.body());
                    log.warn("[CopilotTrace] LLM request rejected. traceId={}, threadId={}, status={}, responseBytes={}",
                            traceId,
                            request.threadId(),
                            response.statusCode(),
                            errorBody.getBytes(StandardCharsets.UTF_8).length);
                    if (debugEnabled) {
                        log.info("[CopilotDebug] LLM error response: {}", errorBody);
                    }
                    sink.send(ServerMessage.error(errorBody));
                    sink.complete();
                    return;
                }

                readStream(response.body(), sink, assistantMessageId, reasoningMessageId, reasoningContent, assistantContent, streamingToolCalls, streamState, traceId, request.threadId());
                completeOpenSections(sink, assistantMessageId, reasoningMessageId, streamState);
                allReasoning.append(reasoningContent);
                allAnswers.append(assistantContent);
                historyCalls.addAll(toHistoryToolCalls(streamingToolCalls, request));
                emitToolCalls(sink, streamingToolCalls, mcpTools, demo);
                boolean calledMcp = streamingToolCalls.values().stream()
                        .anyMatch(call -> call.name != null && mcpTools.containsKey(call.name));
                if ((demo || calledMcp) && !streamingToolCalls.isEmpty()) {
                    boolean hasFrontendCalls = !demo && streamingToolCalls.values().stream()
                            .anyMatch(call -> call.name == null || !mcpTools.containsKey(call.name));
                    if (!hasFrontendCalls && round == MAX_MODEL_REQUESTS - 1) {
                        String type = calledMcp ? "MCP" : "Demo";
                        throw new IllegalStateException(type + " tool model-request limit reached (3).");
                    }
                    ArrayNode messages = (ArrayNode) body.get("messages");
                    ObjectNode assistant = createMessage("assistant", assistantContent.toString());
                    assistant.put("reasoning_content", reasoningContent.toString());
                    ArrayNode calls = objectMapper.createArrayNode();
                    for (StreamingToolCall call : streamingToolCalls.values()) {
                        if (!demo && (call.name == null || !mcpTools.containsKey(call.name))) continue;
                        if (demo && !DEMO_TOOL.equals(call.name) && (call.name == null || !mcpTools.containsKey(call.name))) {
                            throw new IllegalArgumentException("Unsupported demo tool: " + call.name);
                        }
                        if (call.id == null || call.id.isBlank()) throw new IllegalArgumentException("Missing tool_call id.");
                        ObjectNode function = objectMapper.createObjectNode();
                        function.put("name", call.name);
                        function.put("arguments", call.arguments.toString());
                        ObjectNode toolCall = objectMapper.createObjectNode();
                        toolCall.put("id", call.id);
                        toolCall.put("type", "function");
                        toolCall.set("function", function);
                        calls.add(toolCall);
                    }
                    assistant.set("tool_calls", calls);
                    messages.add(assistant);
                    for (StreamingToolCall call : streamingToolCalls.values()) {
                        McpSchema.Tool mcpTool = call.name == null ? null : mcpTools.get(call.name);
                        if (mcpTool == null && !demo) continue;
                        String result = executeServerTool(sink, mcp, mcpTool, call);
                        ObjectNode tool = createMessage("tool", result);
                        tool.put("tool_call_id", call.id);
                        messages.add(tool);
                    }
                    if (!hasFrontendCalls) continue;
                }
                sink.send(ServerMessage.completed());
                log.info("[CopilotTrace] completed sent. traceId={}, threadId={}, reasoningChars={}, answerChars={}, toolCallCount={}, totalElapsedMs={}",
                        traceId,
                        request.threadId(),
                        reasoningContent.length(),
                        assistantContent.length(),
                        streamingToolCalls.size(),
                        elapsedMillis(runStartedAt));

                chatHistoryService.append(
                        request.threadId(),
                        ChatHistoryMessage.assistant(
                                allAnswers.toString(),
                                allReasoning.toString(),
                                historyCalls
                        )
                );
                sink.complete();
                break;
            }
        } catch (Exception exception) {
            log.error("[CopilotTrace] Stream failed. traceId={}, threadId={}, elapsedMs={}",
                    traceId, request.threadId(), elapsedMillis(runStartedAt), exception);
            try {
                sink.send(ServerMessage.error(exception.getMessage()));
                log.info("[CopilotTrace] error sent. traceId={}, threadId={}", traceId, request.threadId());
            } catch (IOException ignored) {
                log.warn("[CopilotTrace] Failed to send error to client. traceId={}, threadId={}",
                        traceId, request.threadId(), ignored);
            }
            sink.completeWithError(exception);
        } finally {
            int remainingStreams = activeStreams.decrementAndGet();
            log.info("[CopilotTrace] Stream task finished. traceId={}, threadId={}, activeStreams={}, totalElapsedMs={}",
                    traceId, request.threadId(), remainingStreams, elapsedMillis(runStartedAt));
        }
    }

    private ObjectNode createDeepSeekRequest(ChatStreamRequest request, List<ChatHistoryMessage> recentMessages,
                                             String userInput) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model);
        body.put("stream", true);
        body.set("messages", createMessages(request, recentMessages, userInput));

        if (request.tools() != null && !request.tools().isEmpty()) {
            body.set("tools", createTools(request.tools()));
            body.put("tool_choice", "auto");
        }

        return body;
    }

    private ArrayNode createMessages(ChatStreamRequest request, List<ChatHistoryMessage> recentMessages,
                                     String userInput) {
        ArrayNode messages = objectMapper.createArrayNode();
        messages.add(createMessage("system", SYSTEM_PROMPT));

        if (request.context() != null && !request.context().isEmpty()) {
            messages.add(createMessage("system", "当前页面上下文：\n" + writeJson(objectMapper.valueToTree(request.context()))));
        }

        for (ChatHistoryMessage historyMessage : recentMessages) {
            if ("user".equals(historyMessage.role())) {
                messages.add(createMessage("user", historyMessage.content()));
            } else if ("assistant".equals(historyMessage.role())) {
                String assistantHistory = buildAssistantHistoryContent(historyMessage);
                if (!assistantHistory.isBlank()) {
                    ObjectNode assistant = createMessage("assistant", assistantHistory);
                    if (demoToolEnabled && historyMessage.reasoningContent() != null) {
                        assistant.put("reasoning_content", historyMessage.reasoningContent());
                    }
                    messages.add(assistant);
                }
            }
        }

        messages.add(createMessage("user", userInput));
        return messages;
    }

    private ObjectNode createMessage(String role, String content) {
        ObjectNode message = objectMapper.createObjectNode();
        message.put("role", role);
        message.put("content", content == null ? "" : content);
        return message;
    }

    private String buildAssistantHistoryContent(ChatHistoryMessage historyMessage) {
        StringBuilder content = new StringBuilder();
        if (historyMessage.content() != null && !historyMessage.content().isBlank()) {
            content.append(historyMessage.content());
        }
        if (historyMessage.toolCalls() != null && !historyMessage.toolCalls().isEmpty()) {
            content.append("\n历史工具调用：").append(writeJson(objectMapper.valueToTree(historyMessage.toolCalls())));
        }
        return content.toString();
    }

    private ArrayNode createTools(List<UiToolDefinition> toolDefinitions) {
        ArrayNode tools = objectMapper.createArrayNode();
        for (UiToolDefinition toolDefinition : toolDefinitions) {
            ObjectNode function = objectMapper.createObjectNode();
            function.put("name", toolDefinition.name());
            function.put("description", toolDefinition.description());
            function.set("parameters", objectMapper.valueToTree(toolDefinition.parameters()));

            ObjectNode tool = objectMapper.createObjectNode();
            tool.put("type", "function");
            tool.set("function", function);
            tools.add(tool);
        }
        return tools;
    }

    private Map<String, McpSchema.Tool> addMcpTools(ObjectNode body, McpSyncClient mcp) throws IOException {
        if (mcp == null) return Map.of();

        List<McpSchema.Tool> discovered;
        try {
            discovered = McpAppTools.listModelTools(mcp);
        } catch (RuntimeException exception) {
            log.warn("MCP tool discovery failed. Continuing without MCP tools.", exception);
            return Map.of();
        }

        ArrayNode tools = body.withArray("tools");
        Map<String, McpSchema.Tool> registered = new LinkedHashMap<>();
        for (McpSchema.Tool tool : discovered) {
            if (tools.valueStream().anyMatch(entry -> tool.name().equals(entry.path("function").path("name").asText()))) {
                log.warn("Skipping MCP tool with a conflicting name: {}", tool.name());
                continue;
            }
            ObjectNode function = tools.addObject().put("type", "function").putObject("function");
            function.put("name", tool.name());
            function.put("description", tool.description());
            function.set("parameters", McpAppTools.toJsonObject(objectMapper, tool.inputSchema()));
            registered.put(tool.name(), tool);
        }
        if (!registered.isEmpty()) {
            body.put("tool_choice", "auto");
        } else if (tools.isEmpty()) {
            body.remove("tools");
        }
        return registered;
    }

    private String executeServerTool(ServerMessageSink sink, McpSyncClient mcp, McpSchema.Tool mcpTool,
                                     StreamingToolCall call) throws IOException {
        String source = mcpTool == null ? "backend" : "mcp";
        sink.send(ServerMessage.toolStarted(call.id, call.name, source));
        JsonNode arguments;
        try {
            arguments = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(call.arguments.toString());
            if (arguments == null || !arguments.isObject()) {
                throw new IllegalArgumentException("Tool arguments must be a JSON object.");
            }
        } catch (RuntimeException | IOException exception) {
            sink.send(ServerMessage.toolFailed(call.id, call.name, source, "Invalid tool arguments."));
            throw exception;
        }
        if (mcpTool != null) return callMcpTool(sink, mcp, mcpTool, call.id, arguments);

        String result;
        try {
            result = writeJson(calculateDemoSum(arguments));
        } catch (RuntimeException exception) {
            sink.send(ServerMessage.toolFailed(call.id, call.name, source, "Tool execution failed."));
            throw exception;
        }
        sink.send(ServerMessage.toolResult(call.id, call.name, result, source, false));
        return result;
    }

    private String callMcpTool(ServerMessageSink sink, McpSyncClient mcp, McpSchema.Tool tool,
                               String callId, JsonNode arguments) throws IOException {
        Map<String, Object> input = objectMapper.convertValue(arguments, new TypeReference<>() {});
        String mcpCallId = "mcp-" + UUID.randomUUID();
        sink.send(ServerMessage.mcpStarted(mcpCallId, tool.name(), callId, input));
        ObjectNode fullResult;
        String content;
        boolean failed;
        try {
            var result = mcp.callTool(McpSchema.CallToolRequest.builder(tool.name()).arguments(input).build());
            failed = Boolean.TRUE.equals(result.isError());
            fullResult = McpAppTools.toJsonObject(objectMapper, result);
            ObjectNode modelResult = fullResult.deepCopy();
            modelResult.remove("_meta");
            content = writeJson(modelResult);
        } catch (RuntimeException | IOException exception) {
            sink.send(ServerMessage.mcpResult(mcpCallId, tool.name(), callId, "MCP request failed.", true));
            sink.send(ServerMessage.toolFailed(callId, tool.name(), "mcp", "MCP request failed."));
            throw exception;
        }
        sink.send(ServerMessage.mcpResult(mcpCallId, tool.name(), callId, content, failed));
        sink.send(ServerMessage.toolResult(callId, tool.name(), content, "mcp", failed));

        String resourceUri = McpAppTools.resourceUri(tool);
        if (resourceUri != null && !failed) {
            sink.send(ServerMessage.mcpApp(callId, tool.name(), resourceUri, arguments, fullResult));
        }
        return content;
    }

    private ArrayNode createDemoTools() {
        ObjectNode parameters = objectMapper.createObjectNode();
        parameters.put("type", "object");
        ObjectNode numbers = objectMapper.createObjectNode();
        numbers.put("type", "array");
        numbers.set("items", objectMapper.createObjectNode().put("type", "number"));
        parameters.set("properties", objectMapper.createObjectNode().set("numbers", numbers));
        parameters.set("required", objectMapper.createArrayNode().add("numbers"));
        parameters.put("additionalProperties", false);
        return createTools(List.of(new UiToolDefinition(DEMO_TOOL,
                "Calculate the sum of the supplied numbers. Returns the original input, count and exact sum.",
                objectMapper.convertValue(parameters, Map.class))));
    }

    private ObjectNode calculateDemoSum(JsonNode arguments) {
        JsonNode numbers = arguments.path("numbers");
        if (!arguments.isObject() || !numbers.isArray() || numbers.size() > 1000) {
            throw new IllegalArgumentException("demo_calculate_sum requires a numbers array (at most 1000 values).");
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode number : numbers) {
            if (!number.isNumber()) throw new IllegalArgumentException("Every numbers item must be numeric.");
            sum = sum.add(number.decimalValue());
        }
        ObjectNode result = objectMapper.createObjectNode();
        result.put("tool", DEMO_TOOL);
        result.set("numbers", numbers.deepCopy());
        result.put("count", numbers.size());
        result.put("sum", sum);
        return result;
    }

    private void readStream(
            InputStream inputStream,
            ServerMessageSink sink,
            String assistantMessageId,
            String reasoningMessageId,
            StringBuilder reasoningContent,
            StringBuilder assistantContent,
            Map<Integer, StreamingToolCall> streamingToolCalls,
            StreamState streamState,
            String traceId,
            String threadId
    ) throws IOException {
        long streamStartedAt = System.nanoTime();
        int dataChunkCount = 0;
        boolean doneReceived = false;
        boolean firstDataLogged = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || !line.startsWith("data:")) continue;

                String data = line.substring("data:".length()).trim();
                if ("[DONE]".equals(data)) {
                    doneReceived = true;
                    break;
                }

                dataChunkCount += 1;
                if (!firstDataLogged) {
                    firstDataLogged = true;
                    log.info("[CopilotTrace] First LLM SSE data received. traceId={}, threadId={}, elapsedMs={}",
                            traceId, threadId, elapsedMillis(streamStartedAt));
                }

                JsonNode chunk = readJson(data);
                JsonNode delta = chunk.path("choices").path(0).path("delta");
                boolean hadThinking = streamState.thinkingStarted;
                boolean hadContent = streamState.contentStarted;
                handleReasoningDelta(sink, reasoningMessageId, delta, reasoningContent, streamState);
                handleContentDelta(sink, assistantMessageId, reasoningMessageId, delta, assistantContent, streamState);
                handleToolCallDelta(delta, streamingToolCalls);
                if (!hadThinking && streamState.thinkingStarted) {
                    log.info("[CopilotTrace] First thinking event forwarded. traceId={}, threadId={}", traceId, threadId);
                }
                if (!hadContent && streamState.contentStarted) {
                    log.info("[CopilotTrace] First answer event forwarded. traceId={}, threadId={}", traceId, threadId);
                }
            }
        }
        log.info("[CopilotTrace] LLM SSE stream ended. traceId={}, threadId={}, dataChunkCount={}, doneReceived={}, elapsedMs={}",
                traceId, threadId, dataChunkCount, doneReceived, elapsedMillis(streamStartedAt));
        if (!doneReceived) throw new IOException("Model stream ended before [DONE].");
    }

    private String createTraceId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private long elapsedMillis(long startedAt) {
        return Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
    }

    private void handleReasoningDelta(
            ServerMessageSink sink,
            String assistantMessageId,
            JsonNode delta,
            StringBuilder reasoningContent,
            StreamState streamState
    ) throws IOException {
        JsonNode reasoningDelta = delta.path("reasoning_content");
        if (!reasoningDelta.isTextual() || reasoningDelta.asText().isEmpty()) return;

        if (!streamState.thinkingStarted) {
            streamState.thinkingStarted = true;
            sink.send(ServerMessage.thinkingStarted(assistantMessageId));
        }

        String content = reasoningDelta.asText();
        reasoningContent.append(content);
        sink.send(ServerMessage.thinkingDelta(assistantMessageId, content));
    }

    private void handleContentDelta(
            ServerMessageSink sink,
            String assistantMessageId,
            String reasoningMessageId,
            JsonNode delta,
            StringBuilder assistantContent,
            StreamState streamState
    ) throws IOException {
        JsonNode contentDelta = delta.path("content");
        if (!contentDelta.isTextual() || contentDelta.asText().isEmpty()) return;

        if (streamState.thinkingStarted && !streamState.thinkingCompleted) {
            streamState.thinkingCompleted = true;
            sink.send(ServerMessage.thinkingCompleted(reasoningMessageId));
        }

        if (!streamState.contentStarted) {
            streamState.contentStarted = true;
            sink.send(ServerMessage.streamingStarted(assistantMessageId));
        }

        String content = contentDelta.asText();
        assistantContent.append(content);
        sink.send(ServerMessage.streaming(assistantMessageId, content));
    }

    private void handleToolCallDelta(JsonNode delta, Map<Integer, StreamingToolCall> streamingToolCalls) {
        JsonNode toolCalls = delta.path("tool_calls");
        if (!toolCalls.isArray()) return;

        for (JsonNode toolCallDelta : toolCalls) {
            int index = toolCallDelta.path("index").asInt(streamingToolCalls.size());
            StreamingToolCall toolCall = streamingToolCalls.computeIfAbsent(index, ignored -> new StreamingToolCall());
            if (toolCallDelta.path("id").isTextual()) {
                toolCall.id = toolCallDelta.path("id").asText();
            }
            if (toolCallDelta.path("type").isTextual()) {
                toolCall.type = toolCallDelta.path("type").asText();
            }
            JsonNode function = toolCallDelta.path("function");
            if (function.path("name").isTextual()) {
                toolCall.name = function.path("name").asText();
            }
            if (function.path("arguments").isTextual()) {
                toolCall.arguments.append(function.path("arguments").asText());
            }
        }
    }

    private void completeOpenSections(ServerMessageSink sink, String assistantMessageId, String reasoningMessageId, StreamState streamState) throws IOException {
        if (streamState.thinkingStarted && !streamState.thinkingCompleted) {
            streamState.thinkingCompleted = true;
            sink.send(ServerMessage.thinkingCompleted(reasoningMessageId));
        }
        if (streamState.contentStarted) {
            sink.send(ServerMessage.streamingCompleted(assistantMessageId));
        }
    }

    private void emitToolCalls(ServerMessageSink sink, Map<Integer, StreamingToolCall> streamingToolCalls,
                               Map<String, McpSchema.Tool> mcpTools, boolean demo) throws IOException {
        for (StreamingToolCall streamingToolCall : streamingToolCalls.values()) {
            if (streamingToolCall.name == null || streamingToolCall.name.isBlank()
                    || mcpTools.containsKey(streamingToolCall.name)) continue;
            for (Map<String, Object> arguments : streamingToolCall.parsedArgumentObjects()) {
                if (debugEnabled) {
                    log.info("[CopilotDebug] LLM tool call arguments. name={}, rawArguments={}, parsedArguments={}",
                            streamingToolCall.name,
                            streamingToolCall.arguments,
                            writeDebugJson(arguments)
                    );
                }
                String source = demo && DEMO_TOOL.equals(streamingToolCall.name) ? "backend" : "frontend";
                sink.send(ServerMessage.functionCall(streamingToolCall.id, streamingToolCall.name, arguments, source));
            }
        }
    }

    private List<Map<String, Object>> toHistoryToolCalls(Map<Integer, StreamingToolCall> streamingToolCalls, ChatStreamRequest request) {
        List<Map<String, Object>> historyToolCalls = new ArrayList<>();
        for (StreamingToolCall streamingToolCall : streamingToolCalls.values()) {
            if (streamingToolCall.name == null || streamingToolCall.name.isBlank()) continue;
            for (Map<String, Object> arguments : streamingToolCall.parsedArgumentObjects()) {
                Map<String, Object> toolCall = new LinkedHashMap<>();
                toolCall.put("id", streamingToolCall.id);
                toolCall.put("type", streamingToolCall.type);
                toolCall.put("name", streamingToolCall.name);
                toolCall.put("arguments", arguments);
                historyToolCalls.add(toolCall);
            }
        }
        return historyToolCalls;
    }

    private String writeJson(JsonNode jsonNode) {
        try {
            return objectMapper.writeValueAsString(jsonNode);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to serialize JSON.", exception);
        }
    }

    private JsonNode readJson(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("Failed to parse JSON.", exception);
        }
    }

    private String writePrettyJson(JsonNode jsonNode) {
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(jsonNode);
        } catch (JsonProcessingException exception) {
            return writeJson(jsonNode);
        }
    }

    private String writeDebugJson(Object value) {
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            return String.valueOf(value);
        }
    }

    private String readAll(InputStream inputStream) throws IOException {
        return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
    }

    private String trimTrailingSlash(String value) {
        if (value.endsWith("/")) {
            return value.substring(0, value.length() - 1);
        }
        return value;
    }

    private abstract class ServerMessageSink {
        private final String runId;
        private final String turnId;

        private ServerMessageSink(ChatStreamRequest request, String traceId) {
            runId = request.runId() == null || request.runId().isBlank() ? traceId : request.runId();
            turnId = request.turnId() == null || request.turnId().isBlank() ? runId : request.turnId();
        }

        final void send(ServerMessage message) throws IOException {
            sendPayload(message.event(), writeJson(objectMapper.valueToTree(message.forRun(runId, turnId))));
        }

        abstract void sendPayload(String event, String payload) throws IOException;

        abstract void complete();

        abstract void completeWithError(Exception exception);
    }

    private class SseServerMessageSink extends ServerMessageSink {
        private final SseEmitter emitter;

        private SseServerMessageSink(SseEmitter emitter, ChatStreamRequest request, String traceId) {
            super(request, traceId);
            this.emitter = emitter;
        }

        @Override
        void sendPayload(String event, String payload) throws IOException {
            emitter.send(SseEmitter.event().name(event).data(payload));
        }

        @Override
        public void complete() {
            emitter.complete();
        }

        @Override
        public void completeWithError(Exception exception) {
            emitter.completeWithError(exception);
        }
    }

    private class WebSocketServerMessageSink extends ServerMessageSink {
        private final WebSocketSession session;

        private WebSocketServerMessageSink(WebSocketSession session, ChatStreamRequest request, String traceId) {
            super(request, traceId);
            this.session = session;
        }

        @Override
        void sendPayload(String event, String payload) throws IOException {
            synchronized (session) {
                if (session.isOpen()) {
                    session.sendMessage(new TextMessage(payload));
                }
            }
        }

        @Override
        public void complete() {
            // Keep the socket open for the next run.
        }

        @Override
        public void completeWithError(Exception exception) {
            // Keep the socket open; an error event is sent when possible.
        }
    }

    private static class StreamState {
        private boolean thinkingStarted;
        private boolean thinkingCompleted;
        private boolean contentStarted;
    }

    private class StreamingToolCall {
        private String id;
        private String type = "function";
        private String name;
        private final StringBuilder arguments = new StringBuilder();

        private List<Map<String, Object>> parsedArgumentObjects() {
            if (arguments.isEmpty()) {
                return List.of(Map.of());
            }
            String rawArguments = arguments.toString();
            try {
                JsonNode jsonNode = readJson(rawArguments);
                return List.of(objectMapper.convertValue(jsonNode, Map.class));
            } catch (RuntimeException ignored) {
                return readConcatenatedArgumentObjects(rawArguments);
            }
        }

        private List<Map<String, Object>> readConcatenatedArgumentObjects(String rawArguments) {
            try {
                MappingIterator<Map> iterator = objectMapper.readerFor(Map.class).readValues(rawArguments);
                List<Map<String, Object>> parsedArguments = new ArrayList<>();
                while (iterator.hasNext()) {
                    parsedArguments.add(new LinkedHashMap<>(iterator.next()));
                }
                return parsedArguments.isEmpty() ? List.of(Map.of("rawArguments", rawArguments)) : parsedArguments;
            } catch (IOException exception) {
                return List.of(Map.of("rawArguments", rawArguments));
            }
        }
    }
}
