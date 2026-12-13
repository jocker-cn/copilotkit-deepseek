package com.copilotkit.be.command;

import com.copilotkit.be.history.ChatHistoryService;
import com.copilotkit.be.protocol.ChatStreamRequest;
import com.copilotkit.be.service.DeepSeekStreamingChatService;
import com.copilotkit.be.web.DeepSeekStreamController;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import com.copilotkit.be.workspace.*;
import static org.mockito.Mockito.*;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ChatCommandResolverTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final WorkspaceCatalog catalog;
    private final ChatCommandResolver resolver;

    ChatCommandResolverTest() throws Exception {
        var store = new TestStore();
        catalog = new WorkspaceCatalog(store, new McpRegistry(store, "", ""));
        resolver = new ChatCommandResolver(catalog);
    }
    private static final String INPUT = """
            {"threadId":"work:agent-a","runId":"run-a","turnId":"turn-a","message":"[风险检查]对比[基金 B、基金 C]",
             "submissionId":"s1","parts":[
              {"kind":"reference","pluginId":"research","revision":7,"commandId":"check","refId":"r1"},
              {"kind":"text","text":"对比"},
              {"kind":"intent","pluginId":"research","revision":7,"commandId":"screen","refId":"r2",
               "args":{"fundIds":["F02","F03"]}}
             ]}
            """;

    private String resolve(String json) throws Exception {
        return resolver.resolve(mapper.readValue(json, ChatStreamRequest.class)).text();
    }

    @Test
    void validatesBeforeAcceptingAndNeverMatchesDisplayLabels() throws Exception {
        for (String invalid : List.of(
                INPUT.replace("research", "unknown"), INPUT.replace("\"revision\":7", "\"revision\":8"),
                INPUT.replace("check", "unknown"), INPUT.replace("F03", "F99"), INPUT.replace("F03", "F02"),
                INPUT.replace("r2", "r1"), INPUT.replace("\"intent\"", "\"reference\""),
                INPUT.replace("\"fundIds\":", "\"other\":1,\"fundIds\":"), INPUT.replace("\"text\":\"对比\"", "\"text\":\" \"")
        )) {
            assertThrows(IllegalArgumentException.class, () -> resolve(invalid));
        }
        String answer = resolve(INPUT);
        assertTrue(answer.indexOf("风险因素") < answer.indexOf("对比"));
        assertTrue(answer.indexOf("对比") < answer.indexOf("F02"));
        assertTrue(answer.indexOf("F02") < answer.indexOf("F03"));
        assertFalse(answer.contains("F01"));
        assertThrows(IllegalArgumentException.class, () -> resolve(INPUT));
        assertEquals(answer, resolve(INPUT.replace("work:agent-a", "work:agent-b")));
        assertEquals("@风险检查", resolver.resolve(new ChatStreamRequest("plain", "@风险检查", null, List.of())).text());
    }

    @Test
    void resolvesFixedSkillAndAgentVersionsAndRejectsASecondAgent() throws Exception {
        var agent = INPUT.replace("check", "ask");
        var duplicate = agent.replace("{\"kind\":\"text\"", """
                {"kind":"reference","pluginId":"research","revision":7,"commandId":"ask","refId":"r3"},{"kind":"text"\
                """);
        assertThrows(IllegalArgumentException.class, () -> resolve(duplicate));
        assertTrue(resolve(agent).contains("投研分析师"));
        assertTrue(resolve(INPUT.replace("s1", "s2").replace(
                "\"research\",\"revision\":7,\"commandId\":\"check\"",
                "\"skill:release-skill\",\"revision\":1,\"commandId\":\"use\"")).contains("回滚记录"));
    }

    @Test
    void resolvesPublishedSkillsAndLinkedReferencesWithoutBrowserRegistration() throws Exception {
        String source = "---\nname: custom\ndescription: description\n---\nRead [guide](references/guide.md)";
        var pkg = new SkillPackage("custom", 0, "test", "custom", List.of(), List.of(
                new SkillPackage.File("SKILL.md", source.getBytes(StandardCharsets.UTF_8)),
                new SkillPackage.File("references/guide.md", "guide contents".getBytes(StandardCharsets.UTF_8)),
                new SkillPackage.File("assets/private.txt", "not in prompt".getBytes(StandardCharsets.UTF_8))));
        String input = INPUT.replace("\"research\",\"revision\":7,\"commandId\":\"check\"",
                "\"skill:custom\",\"revision\":1,\"commandId\":\"use\"");
        assertThrows(IllegalArgumentException.class, () -> resolve(input));
        catalog.publish(pkg);
        String result = resolve(input);
        assertTrue(result.contains("guide contents"));
        assertFalse(result.contains("not in prompt"));
        catalog.change("skills", "custom", 1, false);
        assertThrows(IllegalArgumentException.class, () -> resolve(input.replace("s1", "s2")));
    }

    @Test
    void streamsAgainstLocalModelAndRejectsInvalidOrDuplicateSubmissionsBeforeHistoryAndModel() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new CopyOnWriteArrayList<String>();
        server.createContext("/", exchange -> {
            calls.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = """
                    data: {"choices":[{"delta":{"content":"ok"},"finish_reason":null}]}

                    data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                    data: [DONE]

                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var history = mock(ChatHistoryService.class);
            var service = new DeepSeekStreamingChatService(history, mapper, resolver, "test",
                    "http://127.0.0.1:" + server.getAddress().getPort(), false, "test", false);
            var mvc = MockMvcBuilders.standaloneSetup(new DeepSeekStreamController(service)).build();
            var requests = List.of(INPUT.replace("F03", "invalid"), INPUT, INPUT);
            for (int i = 0; i < requests.size(); i++) {
                var result = mvc.perform(post("/api/deepseek/chat/stream").contentType(MediaType.APPLICATION_JSON)
                                .accept(MediaType.TEXT_EVENT_STREAM).content(requests.get(i)))
                        .andExpect(request().asyncStarted()).andReturn();
                result.getAsyncResult(10_000);
                mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                        .andExpect(content().string(containsString(i == 1 ? "event:completed" : "event:error")));
            }
            assertEquals(1, calls.size());
            var messages = mapper.readTree(calls.getFirst()).path("messages");
            var last = messages.get(messages.size() - 1);
            assertEquals("user", last.path("role").asText());
            assertTrue(last.path("content").asText().contains("风险因素"));
            assertTrue(last.path("content").asText().contains("F02"));
            verify(history, times(2)).append(eq("work:agent-a"), any());
        } finally {
            server.stop(0);
        }
    }
}
