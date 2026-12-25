package com.tomato.live.dispatch;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.dispatch.DispatchDtos.AcceptOfferResponse;
import com.tomato.live.dispatch.DispatchDtos.RiderOffersResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderDispatchController {

    private final DispatchService dispatchService;

    public RiderDispatchController(DispatchService dispatchService) {
        this.dispatchService = dispatchService;
    }

    @GetMapping("/{id}/offers")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public RiderOffersResponse getOffers(
            @PathVariable UUID id,
            @AuthenticationPrincipal Jwt jwt
    ) {
        return dispatchService.getActiveOffersForRider(id, CurrentActor.from(jwt));
    }

    @PostMapping("/{id}/offers/{offerId}/accept")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public AcceptOfferResponse acceptOffer(
            @PathVariable UUID id,
            @PathVariable UUID offerId,
            @AuthenticationPrincipal Jwt jwt
    ) {
        return dispatchService.acceptOffer(id, offerId, CurrentActor.from(jwt));
    }
}
