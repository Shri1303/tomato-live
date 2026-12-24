package com.tomato.live.eval;

import com.tomato.live.eval.EvalDtos.EvalActorsRequest;
import com.tomato.live.eval.EvalDtos.EvalActorsResponse;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(prefix = "tomato.eval", name = "hooks-enabled", havingValue = "true")
public class EvalController {

    private final EvalService evalService;

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    @PostMapping("/actors")
    @ResponseStatus(HttpStatus.CREATED)
    public EvalActorsResponse createActors(@Valid @RequestBody EvalActorsRequest request) {
        return evalService.createActors(request);
    }
}
