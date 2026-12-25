package com.tomato.live.dispatch;

import com.tomato.live.dispatch.DispatchScoringService.SurgeMetrics;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/dispatch")
public class DispatchMetricsController {

    private final DispatchScoringService scoringService;

    public DispatchMetricsController(DispatchScoringService scoringService) {
        this.scoringService = scoringService;
    }

    @GetMapping("/metrics")
    public SurgeMetrics metrics() {
        return scoringService.evaluateSurge();
    }
}
