package com.finguard.backend.intelligence.events;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * One-off backfill or repair: start once with {@code ANALYTICS_REFRESH_REBUILD_ON_START=true}, then remove the setting
 * (docs/runbooks/event-replay.md).
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "analytics.refresh.rebuild-on-start", havingValue = "true")
public class SummaryRebuildOnStart implements ApplicationRunner {

    private final MonthlySummaryService summaries;

    @Override
    public void run(ApplicationArguments args) {
        summaries.rebuildAll();
    }
}
