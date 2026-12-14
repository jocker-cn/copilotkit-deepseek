package com.copilotkit.be.service;

import com.copilotkit.be.command.ChatCommandResolver;
import com.copilotkit.be.workspace.WorkspaceCatalog;
import com.copilotkit.be.history.ChatHistoryService;
import com.copilotkit.be.protocol.AgUiRunMapper;
import com.copilotkit.be.protocol.ChatStreamRequest;
import com.copilotkit.be.protocol.ClientRunRequest;
import com.copilotkit.be.protocol.ServerMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class DeepSeekToolLoopTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    @Test
    void mapsRunToUserTurnAndSerializesResultWithIndependentMcpId() throws Exception {
        var request = mapper.readValue("""
                {"event":"run","input":{"threadId":"thread-1","runId":"run-1","messages":[
                  {"role":"user","id":"turn-1","content":"Use the clock"},
                  {"role":"assistant","id":"answer-1","content":"Looking up the time"}
                ]}}
                """, ClientRunRequest.class);
        var stream = new AgUiRunMapper(false, mapper).toChatStreamRequest(request);
        assertEquals("Use the clock", stream.message());
        var result = mapper.valueToTree(ServerMessage.mcpResult("mcp-1", "test_clock", "tool-1", "failed", true)
                .forRun(stream.runId(), stream.turnId()));
        assertEquals("run-1", result.path("runId").asText());
        assertEquals("turn-1", result.path("turnId").asText());
        assertEquals("mcp-1", result.at("/message/id").asText());
        assertEquals("tool-1", result.at("/message/parentToolCallId").asText());
        assertEquals("failed", result.at("/message/status").asText());
        assertFalse(result.path("isCompleted").asBoolean());
    }

    @AfterEach
    void closeServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void executesRealSumAndFeedsCompleteResultAndReasoningBackBeforeFinalAnswer() throws Exception {
        var run = run(true, List.of(toolRound("call-original", "[1.25,2.75]"), answerRound("The sum is 4.")));
        assertEquals(2, run.requests.size());
        var followup = run.requests.get(1).path("messages");
        var tool = followup.get(followup.size() - 1);
        var assistant = followup.get(followup.size() - 2);
        assertEquals("tool", tool.path("role").asText());
        assertEquals("call-original", tool.path("tool_call_id").asText());
        assertEquals("Let me calculate.", assistant.path("reasoning_content").asText());
        assertEquals("call-original", assistant.path("tool_calls").get(0).path("id").asText());
        var result = mapper.readTree(tool.path("content").asText());
        assertEquals(0, result.path("sum").decimalValue().compareTo(new java.math.BigDecimal("4")));
        assertEquals(2, result.path("count").asInt());
        assertEquals(mapper.readTree("[1.25,2.75]"), result.path("numbers"));
        assertEquals(1, count(run, "run_started"));
        assertEquals(1, count(run, "function_call"));
        assertEquals(1, count(run, "tool_result"));
        assertEquals(1, count(run, "completed"));
        assertEquals(0, count(run, "error"));
        var call = run.messages.stream().filter(m -> m.event().equals("function_call")).findFirst().orElseThrow();
        var output = run.messages.stream().filter(m -> m.event().equals("tool_result")).findFirst().orElseThrow();
        assertEquals(call.message().id(), output.message().id());
        assertEquals("backend", call.message().source());
        assertEquals("completed", output.message().status());
        assertEquals(1, count(run, "tool_started"));
        assertTrue(run.messages.stream().allMatch(event ->
                "turn-1".equals(event.turnId()) && "run-1".equals(event.runId())));
        assertEquals(result, mapper.readTree(output.message().content()));
        assertTrue(run.messages.stream().anyMatch(m -> m.event().equals("streaming") && m.message().content().equals("The sum is 4.")));
    }

    @Test
    void omitsDeepSeekReasoningWhenReturningToolResultsToOpenAi() throws Exception {
        var run = run(true, List.of(toolRound("call-1", "[1,2]"), answerRound("3")), null, "openai");
        assertEquals(2, run.requests.size());
        var messages = run.requests.getLast().path("messages");
        assertFalse(messages.get(messages.size() - 2).has("reasoning_content"));
        assertEquals("call-1", messages.get(messages.size() - 1).path("tool_call_id").asText());
        assertEquals(1, count(run, "completed"));
    }

    @Test
    void preservesMultipleSameNameCallsAndSeparateThinkingSegmentsInOneRun() throws Exception {
        var run = run(true, List.of(toolRound("one", "[1,2]"), toolRound("two", "[3,4]"), answerRound("3 and 7")));
        assertEquals(3, run.requests.size());
        assertEquals(2, count(run, "tool_result"));
        assertEquals(1, count(run, "completed"));
        var thoughtIds = run.messages.stream().filter(m -> m.event().equals("thinking_started")).map(m -> m.message().id()).distinct().toList();
        assertEquals(3, thoughtIds.size());
        var thirdRequest = run.requests.get(2).path("messages");
        assertEquals("two", thirdRequest.get(thirdRequest.size() - 1).path("tool_call_id").asText());
        assertEquals("one", thirdRequest.get(thirdRequest.size() - 3).path("tool_call_id").asText());
    }

    @Test
    void doesNotEnableOrExecuteDemoToolsByDefault() throws Exception {
        var run = run(false, List.of(toolRound("not-executed", "[1,2]")));
        assertEquals(1, run.requests.size());
        assertFalse(run.requests.getFirst().has("tools"));
        assertEquals(0, count(run, "tool_result"));
        assertEquals(1, count(run, "completed"));
    }

    @Test
    void reportsInvalidArgumentsWithoutFabricatingResultOrCompletion() throws Exception {
        var run = run(true, List.of(toolRound("invalid", "[1,\"bad\"]")));
        assertEquals(1, run.requests.size());
        assertEquals(0, count(run, "tool_result"));
        assertEquals(0, count(run, "completed"));
        assertEquals(1, count(run, "error"));
        var failure = run.messages.stream().filter(m -> m.event().equals("tool_failed")).findFirst().orElseThrow();
        assertEquals("invalid", failure.message().id());
        assertEquals("failed", failure.message().status());
    }

    @Test
    void emitsLinkedMcpLifecycleAndAppPayload() throws Exception {
        var run = run(false, List.of(toolRound("clock-call", "test_clock", "{}"), answerRound("Clock ready.")), false);
        var workflow = run.messages.stream().filter(m -> m.message() != null && m.message().name() != null).toList();
        assertEquals(List.of("tool_started", "mcp_started", "mcp_result", "tool_result", "mcp_app"),
                workflow.stream().map(ServerMessage::event).toList());
        var start = workflow.get(1).message();
        var result = workflow.get(2).message();
        assertEquals(start.id(), result.id());
        assertEquals("clock-call", start.parentToolCallId());
        assertEquals(start.parentToolCallId(), result.parentToolCallId());
        assertEquals("completed", result.status());
        assertEquals("clock-call", workflow.getLast().message().id());
        assertEquals("ui://clock/index.html", workflow.getLast().message().arguments().get("resourceUri"));
    }

    @Test
    void reportsMcpToolErrorOnBothCallsAndContinuesWithoutAppPayload() throws Exception {
        var run = run(false, List.of(toolRound("clock-call", "test_clock", "{}"), answerRound("Clock unavailable.")), true);
        assertEquals(0, count(run, "mcp_app"));
        assertEquals(1, count(run, "completed"));
        var results = run.messages.stream()
                .filter(m -> List.of("mcp_result", "tool_result").contains(m.event())).toList();
        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(event -> "failed".equals(event.message().status())));
    }

    @Test
    void limitsModelRequestsRatherThanLoopingForever() throws Exception {
        var run = run(true, List.of(toolRound("one", "[1]"), toolRound("two", "[2]"), toolRound("three", "[3]")));
        assertEquals(3, run.requests.size());
        assertEquals(2, count(run, "tool_result"));
        assertEquals(0, count(run, "completed"));
        assertEquals(1, count(run, "error"));
        assertTrue(run.messages.getLast().error().contains("limit"));
    }

    @Test
    void detectsPrematureModelStreamClosure() throws Exception {
        var run = run(true, List.of(answerRound("partial").replace("data: [DONE]\n\n", "")));
        assertEquals(1, count(run, "error"));
        assertEquals(0, count(run, "completed"));
    }

    private Execution run(boolean enabled, List<String> responses) throws Exception {
        return run(enabled, responses, null);
    }

    private Execution run(boolean enabled, List<String> responses, Boolean mcpError) throws Exception {
        return run(enabled, responses, mcpError, "deepseek");
    }

    private Execution run(boolean enabled, List<String> responses, Boolean mcpError, String provider) throws Exception {
        var requests = new CopyOnWriteArrayList<JsonNode>();
        var messages = new CopyOnWriteArrayList<ServerMessage>();
        var requestIndex = new AtomicInteger();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            requests.add(mapper.readTree(exchange.getRequestBody()));
            int index = requestIndex.getAndIncrement();
            byte[] response = responses.get(Math.min(index, responses.size() - 1)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) { output.write(response); }
        });
        if (mcpError != null) {
            server.createContext("/mcp", exchange -> {
                try (exchange) {
                    if (!"POST".equals(exchange.getRequestMethod())) {
                        exchange.sendResponseHeaders(405, -1);
                        return;
                    }
                    JsonNode request = mapper.readTree(exchange.getRequestBody());
                    if (!request.has("id")) {
                        exchange.sendResponseHeaders(202, -1);
                        return;
                    }
                    String result = switch (request.path("method").asText()) {
                        case "initialize" -> """
                                {"protocolVersion":"%s","capabilities":{"tools":{}},"serverInfo":{"name":"test","version":"1"}}
                                """.formatted(request.at("/params/protocolVersion").asText());
                        case "tools/list" -> """
                                {"tools":[{"name":"test_clock","inputSchema":{"type":"object"},
                                  "_meta":{"ui":{"resourceUri":"ui://clock/index.html"}}}]}
                                """;
                        case "tools/call" -> """
                                {"content":[{"type":"text","text":"clock result"}],"isError":%s}
                                """.formatted(mcpError);
                        default -> throw new IllegalStateException("Unexpected MCP method: " + request.path("method"));
                    };
                    var response = mapper.createObjectNode().put("jsonrpc", "2.0");
                    response.set("id", request.get("id"));
                    response.set("result", mapper.readTree(result));
                    byte[] payload = mapper.writeValueAsBytes(response);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, payload.length);
                    exchange.getResponseBody().write(payload);
                }
            });
        }
        server.start();
        var terminal = new CountDownLatch(1);
        var session = mock(WebSocketSession.class);
        when(session.isOpen()).thenReturn(true);
        when(session.getId()).thenReturn("test-socket");
        doAnswer(invocation -> {
            TextMessage text = invocation.getArgument(0);
            var message = mapper.readValue(text.getPayload(), ServerMessage.class);
            messages.add(message);
            if (Boolean.TRUE.equals(message.isCompleted())) terminal.countDown();
            return null;
        }).when(session).sendMessage(any(TextMessage.class));
        var service = new StreamingChatService(mock(ChatHistoryService.class), mapper, new ChatCommandResolver(mock(WorkspaceCatalog.class)), provider, "test-key",
                "http://127.0.0.1:" + server.getAddress().getPort(), false, "test-model", enabled);
        if (mcpError != null) {
            ReflectionTestUtils.setField(service, "mcpUrl", "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp");
        }
        service.streamToWebSocket(new ChatStreamRequest("test-thread", "Use the tool to add the numbers", null, List.of(),
                "run-1", "turn-1"), session);
        assertTrue(terminal.await(15, TimeUnit.SECONDS), "Expected a terminal response");
        return new Execution(requests, messages);
    }

    private long count(Execution execution, String type) {
        return execution.messages.stream().filter(m -> m.event().equals(type)).count();
    }

    private String toolRound(String id, String numbers) throws Exception {
        return toolRound(id, "demo_calculate_sum", "{\"numbers\":" + numbers + "}");
    }

    private String toolRound(String id, String name, String arguments) throws Exception {
        var function = mapper.createObjectNode().put("name", name).put("arguments", arguments);
        var call = mapper.createObjectNode().put("index", 0).put("id", id).put("type", "function");
        call.set("function", function);
        var delta = mapper.createObjectNode();
        delta.set("tool_calls", mapper.createArrayNode().add(call));
        return chunk(mapper.createObjectNode().put("reasoning_content", "Let me calculate.")) + chunk(delta) + "data: [DONE]\n\n";
    }

    private String answerRound(String answer) throws Exception {
        return chunk(mapper.createObjectNode().put("reasoning_content", "Result received."))
                + chunk(mapper.createObjectNode().put("content", answer)) + "data: [DONE]\n\n";
    }

    private String chunk(JsonNode delta) throws Exception {
        var choice = mapper.createObjectNode().set("delta", delta);
        var root = mapper.createObjectNode().set("choices", mapper.createArrayNode().add(choice));
        return "data: " + mapper.writeValueAsString(root) + "\n\n";
    }

    private record Execution(List<JsonNode> requests, List<ServerMessage> messages) {}
}
