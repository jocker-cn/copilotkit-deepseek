package com.copilotkit.be.web;

import com.copilotkit.be.command.SessionSkills;
import com.copilotkit.be.protocol.ChatStreamRequest;
import com.copilotkit.be.service.DeepSeekStreamingChatService;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.SessionAttribute;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.WebUtils;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/deepseek")
public class DeepSeekStreamController {

    private final DeepSeekStreamingChatService streamingChatService;

    public DeepSeekStreamController(DeepSeekStreamingChatService streamingChatService) {
        this.streamingChatService = streamingChatService;
    }

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@Valid @RequestBody ChatStreamRequest request,
                             @SessionAttribute(name = "commandSkills", required = false) SessionSkills skills) {
        return skills == null ? streamingChatService.stream(request) : streamingChatService.stream(request, skills);
    }

    @PostMapping("/commands/skills")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void registerSkill(@Valid @RequestBody SessionSkills.Publication skill, HttpSession session) {
        synchronized (WebUtils.getSessionMutex(session)) {
            var registry = (SessionSkills) session.getAttribute("commandSkills");
            if (registry == null) registry = new SessionSkills();
            try {
                registry.register(skill);
            } catch (IllegalArgumentException conflict) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, conflict.getMessage());
            }
            session.setAttribute("commandSkills", registry);
        }
    }
}
