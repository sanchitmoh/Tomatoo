package com.tomato.support;

import com.tomato.common.AuthenticatedActor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final SupportAgent agent;

    public SupportController(SupportAgent agent) {
        this.agent = agent;
    }

    @PostMapping("/ask")
    public SupportAgent.SupportResponse ask(
            @Valid @RequestBody SupportRequest req,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        return agent.ask(req.orderId(), req.question(), actor);
    }

    public record SupportRequest(
            UUID orderId,
            @NotBlank @Size(max = 500) String question
    ) {}
}
