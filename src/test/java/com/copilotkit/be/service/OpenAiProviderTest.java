package com.copilotkit.be.service;

import com.copilotkit.be.history.ChatHistoryMessage;
import com.copilotkit.be.history.ChatHistoryService;
import com.copilotkit.be.web.DeepSeekStreamController;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.ai.model.chat=openai",
        "spring.ai.openai.api-key=test-openai",
        "spring.ai.openai.chat.model=gpt-5.4",
        "spring.ai.deepseek.api-key=",
        "copilot.mcp.url=",
        "copilot.demo-tool.enabled=true"
})
class OpenAiProviderTest {
    private static HttpServer server;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        properties.add("spring.ai.openai.base-url", () -> "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
    }

    @AfterAll
    static void stop() {
        if (server != null) server.stop(0);
    }

    @MockitoBean
    ChatHistoryService history;

    @Test
    void chatClientAndStreamUseSameOpenAiSettings(@Autowired ChatService chat,
                                                  @Autowired DeepSeekStreamController controller,
                                                  @Autowired ObjectMapper mapper) throws Exception {
        var requests = new CopyOnWriteArrayList<String>();
        var auth = new CopyOnWriteArrayList<String>();
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                var body = mapper.readTree(exchange.getRequestBody());
                requests.add(body.toString());
                auth.add(exchange.getRequestHeaders().getFirst("Authorization"));
                boolean stream = body.path("stream").asBoolean();
                String response = stream ? """
                        data: {"choices":[{"delta":{"content":"ok"}}]}

                        data: [DONE]

                        """ : """
                        {"id":"chatcmpl-1","object":"chat.completion","created":1,"model":"gpt-5.4",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}
                        """;
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });

        assertEquals("ok", chat.chat("hello"));
        when(history.getRecentMessages("t")).thenReturn(List.of(
                ChatHistoryMessage.assistant("previous", "private reasoning", List.of())));
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var result = mvc.perform(post("/api/deepseek/chat/stream").contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM).content("""
                                {"threadId":"t","message":"hello"}
                                """))
                .andExpect(request().asyncStarted()).andReturn();
        result.getAsyncResult(10_000);
        mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(content().string(containsString("event:completed")));

        assertEquals(List.of("Bearer test-openai", "Bearer test-openai"), auth);
        for (var request : requests) {
            assertEquals("gpt-5.4", mapper.readTree(request).path("model").asText());
        }
        assertTrue(requests.getLast().contains("previous"));
        assertFalse(requests.getLast().contains("reasoning_content"));
    }
}
