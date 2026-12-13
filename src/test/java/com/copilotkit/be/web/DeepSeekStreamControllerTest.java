package com.copilotkit.be.web;

import com.copilotkit.be.protocol.ChatStreamRequest;
import com.copilotkit.be.service.DeepSeekStreamingChatService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DeepSeekStreamControllerTest {
    @Test
    void acceptsChatStreamRequestAndStreamsNamedSseFrames() throws Exception {
        var service = mock(DeepSeekStreamingChatService.class);
        var emitter = new SseEmitter();
        emitter.send(SseEmitter.event().name("tool_started").data("""
                {"event":"tool_started","runId":"run-a","message":{"id":"tool-a"}}
                """.strip()));
        emitter.complete();
        when(service.stream(any(ChatStreamRequest.class))).thenReturn(emitter);
        var mvc = MockMvcBuilders.standaloneSetup(new DeepSeekStreamController(service)).build();

        var response = mvc.perform(post("/api/deepseek/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("""
                                {"threadId":"thread-a","runId":"run-a","turnId":"user-a",
                                 "message":"Check the latest status","context":{},"tools":[]}
                                """))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(response))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("event:tool_started\ndata:{")));

        var mapped = ArgumentCaptor.forClass(ChatStreamRequest.class);
        verify(service).stream(mapped.capture());
        assertEquals("thread-a", mapped.getValue().threadId());
        assertEquals("run-a", mapped.getValue().runId());
        assertEquals("user-a", mapped.getValue().turnId());
        assertEquals("Check the latest status", mapped.getValue().message());
    }
}
