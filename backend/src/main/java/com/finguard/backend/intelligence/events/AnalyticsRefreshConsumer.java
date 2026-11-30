package com.finguard.backend.intelligence.events;

import com.finguard.backend.common.events.DomainEventConsumer;
import com.finguard.backend.common.events.DomainEventEnvelope;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.time.YearMonth;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Consumer {@code analytics-refresh}: on {@code ledger.period_changed}, recomputes the affected months of that user's
 * summary. Runs in the same transaction as its inbox row, so an event takes effect exactly once.
 *
 * <p>{@code analytics.refresh.enabled=false} switches it off; events are then marked delivered without effect, so
 * re-enabling needs a rebuild ({@code analytics.refresh.rebuild-on-start}).
 */
@Component
public class AnalyticsRefreshConsumer implements DomainEventConsumer {

    public static final String CONSUMER_NAME = "analytics-refresh";

    private final MonthlySummaryService summaries;
    private final boolean enabled;

    public AnalyticsRefreshConsumer(MonthlySummaryService summaries,
                                    @Value("${analytics.refresh.enabled:true}") boolean enabled) {
        this.summaries = summaries;
        this.enabled = enabled;
    }

    @Override
    public String consumerName() {
        return CONSUMER_NAME;
    }

    @Override
    public boolean supports(String eventType) {
        return enabled && DomainEventEnvelope.TYPE_LEDGER_PERIOD_CHANGED.equals(eventType);
    }

    @Override
    public void handle(UUID eventId, String eventType, String aggregateType, String aggregateId,
                       String tenant, String traceId, JsonNode envelopeNode) {
        if (tenant == null || !tenant.startsWith("user:")) {
            throw new IllegalStateException("ledger.period_changed without a user tenant: " + eventId);
        }
        String userId = tenant.substring("user:".length());
        // Sorted and distinct: every consumer takes the month locks in the same order, so two events cannot deadlock.
        SortedSet<YearMonth> months = new TreeSet<>();
        for (JsonNode month : envelopeNode.path("data").path("affectedMonths")) {
            months.add(YearMonth.parse(month.asString()));
        }
        months.forEach(month -> summaries.refresh(userId, month));
    }
}
