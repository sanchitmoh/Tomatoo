package com.tomato.fleet;

import com.tomato.common.AuthenticatedActor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class LocationController {

    private final LocationService locationService;

    public LocationController(LocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    public ResponseEntity<Void> ping(
            @PathVariable UUID id,
            @RequestBody PingRequest req,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        locationService.ingestPing(id, req.lat(), req.lng(), req.ts(), actor);
        return ResponseEntity.accepted().build();
    }

    public record PingRequest(double lat, double lng, Long ts) {}
}
