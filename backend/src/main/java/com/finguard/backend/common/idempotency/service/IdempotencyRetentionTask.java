package com.finguard.backend.common.idempotency.service;

import com.finguard.backend.common.tenant.TenantContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;

/**
 * Scheduled maintenance job purging expired idempotency keys across all tenants (S1-04, 04 §3).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class IdempotencyRetentionTask {

    private final IdempotencyService idempotencyService;
    private final Clock clock;

    @Scheduled(cron = "0 0 * * * *") // Hourly
    public void purgeExpiredKeys() {
        TenantContext.runAsSystem(() -> {
            Instant cutoff = Instant.now(clock);
            int purged = idempotencyService.purgeExpiredKeys(cutoff);
            if (purged > 0) {
                log.info("Purged {} expired idempotency keys as of {}", purged, cutoff);
            }
        });
    }
}

