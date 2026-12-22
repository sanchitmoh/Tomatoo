package com.tomato.eval;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "tomato.eval.enabled", havingValue = "true")
public class EvalStartupWarning {

    private static final Logger log = LoggerFactory.getLogger(EvalStartupWarning.class);

    @PostConstruct
    void warn() {
        log.warn("SECURITY WARNING: EVAL_ENABLED=true — POST /api/eval/actors is ACTIVE and can mint tokens for any role. Do not enable in production.");
    }
}
