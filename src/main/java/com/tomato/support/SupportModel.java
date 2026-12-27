package com.tomato.support;

import com.tomato.common.AuthenticatedActor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Seam #2 from Section 12: two real adapters — OpenRouterSupportModel (LLM) and TemplateSupportModel (fallback).
 */
public interface SupportModel {
    String generateAnswer(String question, Map<String, Object> facts);

    /**
     * Multi-round tool-calling entrypoint (up to 4 rounds).
     * Defaults to single-shot generateAnswer for template fallback and test stubs.
     */
    default String generateAnswerWithTools(String question,
                                           UUID defaultOrderId,
                                           AuthenticatedActor actor,
                                           SupportTools tools,
                                           Map<String, Object> collectedFacts,
                                           List<String> toolsUsed) {
        return generateAnswer(question, collectedFacts);
    }
}
