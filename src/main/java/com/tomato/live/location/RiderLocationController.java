package com.tomato.live.location;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.location.LocationDtos.LocationUpdateRequest;
import com.tomato.live.location.LocationDtos.LocationUpdateResponse;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderLocationController {

    private final RiderLocationService locationService;

    public RiderLocationController(RiderLocationService locationService) {
        this.locationService = locationService;
    }

    @PostMapping("/{id}/location")
    @PreAuthorize("hasAnyRole('RIDER', 'ADMIN')")
    public LocationUpdateResponse updateLocation(
            @PathVariable UUID id,
            @Valid @RequestBody LocationUpdateRequest request,
            @AuthenticationPrincipal Jwt jwt
    ) {
        return locationService.updateLocation(id, request.lat(), request.lng(), CurrentActor.from(jwt));
    }
}
