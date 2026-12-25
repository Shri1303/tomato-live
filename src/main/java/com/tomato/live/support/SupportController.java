package com.tomato.live.support;

import com.tomato.live.auth.CurrentActor;
import com.tomato.live.support.SupportDtos.OpsDelayRecord;
import com.tomato.live.support.SupportDtos.SupportAskRequest;
import com.tomato.live.support.SupportDtos.SupportAskResponse;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    @PostMapping("/ask")
    public SupportAskResponse ask(
            @RequestBody SupportAskRequest request,
            @AuthenticationPrincipal Jwt jwt
    ) {
        return supportService.ask(request, CurrentActor.from(jwt));
    }

    @GetMapping("/ops/delays")
    @PreAuthorize("hasRole('ADMIN')")
    public List<OpsDelayRecord> listDelays(
            @RequestParam(required = false) DelayReason reason,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return supportService.getRecentDelays(reason, limit);
    }
}
