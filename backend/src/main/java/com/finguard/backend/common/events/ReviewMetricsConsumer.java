package com.finguard.backend.common.events;

import com.finguard.backend.common.observability.FinGuardMetrics;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;

import java.util.UUID;

/**
 * Consumer {@code review-metrics}: counts how people judge categories (S2-05), the correction-rate signal for classifier
 * governance. Counted after the inbox row commits, so a redelivered or rolled-back event is not counted twice.
 */
@Component
@RequiredArgsConstructor
public class ReviewMetricsConsumer implements DomainEventConsumer {

    public static final String CONSUMER_NAME = "review-metrics";

    private final FinGuardMetrics metrics;

    @Override
    public String consumerName() {
        return CONSUMER_NAME;
    }

    @Override
    public boolean supports(String eventType) {
        return DomainEventEnvelope.TYPE_CATEGORY_REVIEWED.equals(eventType);
    }

    @Override
    public void handle(UUID eventId, String eventType, String aggregateType, String aggregateId,
                       String tenant, String traceId, JsonNode envelopeNode) {
        JsonNode data = envelopeNode.path("data");
        String decision = data.path("decision").asString(null);
        String source = data.path("previousSource").asString(null);
        String ruleId = data.path("ruleId").asString(null);
        String modelVersion = data.path("modelVersion").asString(null);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                metrics.recordCategoryReviewed(decision, source, ruleId, modelVersion);
            }
        });
    }
}
