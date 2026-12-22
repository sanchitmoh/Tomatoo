package com.tomato.dispatch;

import com.tomato.common.AuthenticatedActor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/riders/{id}/offers")
public class OfferController {

    private final OfferService offerService;

    public OfferController(OfferService offerService) {
        this.offerService = offerService;
    }

    @GetMapping
    public Map<String, List<OfferService.OfferView>> list(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        return Map.of("offers", offerService.listPendingOffers(id, actor));
    }

    @PostMapping("/{offerId}/accept")
    public OfferService.AcceptResponse accept(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        return offerService.accept(id, offerId, actor);
    }

    @PostMapping("/{offerId}/decline")
    public OfferService.DeclineResponse decline(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        return offerService.decline(id, offerId, actor);
    }
}
