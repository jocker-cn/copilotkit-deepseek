package com.copilotkit.be.web;

import com.copilotkit.be.protocol.ChatTestRequest;
import com.copilotkit.be.protocol.ChatTestResponse;
import com.copilotkit.be.service.ChatService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/deepseek")
public class DeepSeekChatController {

    private final ChatService chatService;

    public DeepSeekChatController(ChatService chatService) {
        this.chatService = chatService;
    }

    @PostMapping("/chat")
    public ChatTestResponse chat(@Valid @RequestBody ChatTestRequest request) {
        return new ChatTestResponse(chatService.chat(request.message()));
    }
}
