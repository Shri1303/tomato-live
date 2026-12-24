package com.tomato.live.auth;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/auth")
public class AuthController {

    public record ActorProfile(UUID id, Role role) {}

    @GetMapping("/me")
    public ActorProfile me(@AuthenticationPrincipal Jwt jwt) {
        CurrentActor actor = CurrentActor.from(jwt);
        return new ActorProfile(actor.id(), actor.role());
    }

    @GetMapping("/rider-check")
    @PreAuthorize("hasRole('RIDER')")
    public ActorProfile riderOnly(@AuthenticationPrincipal Jwt jwt) {
        CurrentActor actor = CurrentActor.from(jwt);
        return new ActorProfile(actor.id(), actor.role());
    }
}
