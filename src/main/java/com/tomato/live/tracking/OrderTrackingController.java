package com.tomato.live.tracking;

import com.tomato.live.auth.CurrentActor;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderTrackingController {

    private final TrackingService trackingService;

    public OrderTrackingController(TrackingService trackingService) {
        this.trackingService = trackingService;
    }

    @GetMapping(value = "/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter trackOrder(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt
    ) {
        return trackingService.subscribe(id, CurrentActor.from(jwt));
    }
}
