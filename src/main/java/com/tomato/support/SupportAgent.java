package com.tomato.support;

import com.tomato.common.AuthenticatedActor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Orchestrates read-only tool gathering -> LLM phrasing -> GroundingVerifier -> TemplateSupportModel fallback.
 */
@Service
public class SupportAgent {

    private static final Logger log = LoggerFactory.getLogger(SupportAgent.class);

    private final SupportTools tools;
    private final SupportModel llmModel;
    private final SupportModel templateModel;
    private final GroundingVerifier verifier;
    private final SupportProperties properties;

    public SupportAgent(SupportTools tools,
                        @Qualifier("openRouterSupportModel") SupportModel llmModel,
                        @Qualifier("templateSupportModel") SupportModel templateModel,
                        GroundingVerifier verifier,
                        SupportProperties properties) {
        this.tools = tools;
        this.llmModel = llmModel;
        this.templateModel = templateModel;
        this.verifier = verifier;
        this.properties = properties;
    }

    public SupportResponse ask(UUID orderId, String question, AuthenticatedActor actor) {
        List<String> toolsUsed = new ArrayList<>();
        Map<String, Object> facts = new LinkedHashMap<>();

        UUID targetOrderId = orderId;
        if (targetOrderId == null) {
            List<Map<String, Object>> myOrders = tools.listMyOrders(actor);
            toolsUsed.add("list_my_orders");
            facts.put("my_orders", myOrders);
            if (myOrders.isEmpty()) {
                facts.put("no_active_orders", true);
                return new SupportResponse(templateModel.generateAnswer(question, facts), true, toolsUsed, facts);
            }
            if (myOrders.size() == 1) {
                targetOrderId = UUID.fromString(myOrders.getFirst().get("order_id").toString());
            } else {
                return new SupportResponse(templateModel.generateAnswer(question, facts), true, toolsUsed, facts);
            }
        }

        facts.put("order", tools.getOrder(targetOrderId, actor));
        toolsUsed.add("get_order");

        facts.put("rider_progress", tools.getRiderProgress(targetOrderId, actor));
        toolsUsed.add("get_rider_progress");

        facts.put("dispatch_history", tools.getDispatchHistory(targetOrderId, actor));
        toolsUsed.add("get_dispatch_history");

        DelayResult delay = tools.classifyDelay(targetOrderId, actor);
        facts.put("delay", delay);
        toolsUsed.add("classify_delay");

        if (properties.hasApiKey()) {
            try {
                // Facts are already gathered once above; use single-shot phrasing to avoid duplicate tool/DB queries.
                String draft = llmModel.generateAnswer(question, facts);
                var check = verifier.verify(draft, facts);
                if (check.passed()) {
                    return new SupportResponse(draft, true, toolsUsed, facts);
                }
                log.warn("Support LLM draft failed grounding verification: {}", check.reason());
            } catch (Exception ex) {
                log.warn("Support LLM unavailable, falling back to template: {}", ex.getMessage());
            }
        }

        String fallback = templateModel.generateAnswer(question, facts);
        return new SupportResponse(fallback, false, toolsUsed, facts);
    }

    public record SupportResponse(
            String answer,
            boolean grounded,
            List<String> toolsUsed,
            Map<String, Object> facts
    ) {}
}
