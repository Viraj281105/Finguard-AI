package com.finguard.backend.common.idempotency.service;

import com.finguard.backend.common.idempotency.domain.IdempotencyKeyEntity;
import com.finguard.backend.common.idempotency.domain.IdempotencyKeyRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Service managing RFC/Stripe-style {@code Idempotency-Key} claims, cached replays,
 * payload mismatch detection, and concurrency serialization (S1-04, 04 §3).
 */
@Slf4j
@Service
public class IdempotencyService {

    public static final Duration DEFAULT_TTL = Duration.ofHours(24);
    private static final int MAX_WAIT_ATTEMPTS = 50; // 50 * 100ms = 5 seconds
    private static final long WAIT_INTERVAL_MS = 100L;
    /**
     * A claim still {@code PROCESSING} after this long belongs to a request that died (crash, restart): the same request
     * may take it over. Chosen far above the time any of the protected creation requests takes.
     */
    static final Duration STALE_CLAIM = Duration.ofMinutes(5);

    private final IdempotencyKeyRepository repository;
    private final Clock clock;
    private final TransactionTemplate requiresNewTx;

    public IdempotencyService(IdempotencyKeyRepository repository,
                              Clock clock,
                              PlatformTransactionManager txManager) {
        this.repository = repository;
        this.clock = clock;
        this.requiresNewTx = new TransactionTemplate(txManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Attempts to acquire an idempotency key claim.
     * <ul>
     *   <li>If the key was previously completed with matching payload: returns {@code REPLAY}.</li>
     *   <li>If the key was previously completed with a different payload: returns {@code MISMATCH} (422).</li>
     *   <li>If the key is brand new: inserts a {@code PROCESSING} claim and returns {@code NEW_EXECUTION}.</li>
     *   <li>If concurrent threads race for the same key: winning thread returns {@code NEW_EXECUTION},
     *       losing threads wait up to 5s for completion and then return {@code REPLAY}.</li>
     * </ul>
     */
    public IdempotencyResult acquire(String userId, String key, String requestHash) {
        Instant now = Instant.now(clock);

        IdempotencyResult initial = tryInsertOrGet(userId, key, requestHash, now);
        if (!initial.isConflict()) {
            return initial;
        }

        // Another request is currently processing with this key.
        // Wait/poll for it to reach terminal status.
        for (int i = 0; i < MAX_WAIT_ATTEMPTS; i++) {
            try {
                Thread.sleep(WAIT_INTERVAL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return IdempotencyResult.conflict("Interrupted while waiting for concurrent idempotency key");
            }

            Optional<IdempotencyKeyEntity> existing = findKey(userId, key);
            if (existing.isEmpty()) {
                // The first request failed and released the claim: try to take it.
                IdempotencyResult retry = tryInsertOrGet(userId, key, requestHash, Instant.now(clock));
                if (!retry.isConflict()) {
                    return retry;
                }
            } else if ("COMPLETED".equals(existing.get().getStatus())) {
                IdempotencyKeyEntity entity = existing.get();
                if (!entity.getRequestHash().equals(requestHash)) {
                    return IdempotencyResult.mismatch("Idempotency key was previously used with a different request payload");
                }
                return IdempotencyResult.replay(entity.getResponseStatus(), entity.getResponseBody());
            }
        }

        return IdempotencyResult.conflict("A request with this idempotency key is currently being processed. Please retry shortly.");
    }

    private IdempotencyResult tryInsertOrGet(String userId, String key, String requestHash, Instant now) {
        return requiresNewTx.execute(status -> {
            Optional<IdempotencyKeyEntity> opt = repository.findByUserIdAndIdempotencyKey(userId, key);
            if (opt.isPresent()) {
                IdempotencyKeyEntity entity = opt.get();
                if (entity.getExpiresAt().isBefore(now)) {
                    repository.delete(entity);
                } else if ("COMPLETED".equals(entity.getStatus())) {
                    if (!entity.getRequestHash().equals(requestHash)) {
                        return IdempotencyResult.mismatch("Idempotency key was previously used with a different request payload");
                    }
                    return IdempotencyResult.replay(entity.getResponseStatus(), entity.getResponseBody());
                } else if ("PROCESSING".equals(entity.getStatus())) {
                    Instant staleBefore = now.minus(STALE_CLAIM);
                    if (!entity.getCreatedAt().isBefore(staleBefore)) {
                        return IdempotencyResult.conflict("Key currently in processing");
                    }
                    if (!entity.getRequestHash().equals(requestHash)) {
                        return IdempotencyResult.mismatch("Idempotency key was previously used with a different request payload");
                    }
                    // Conditional update: of several callers that see the stale claim, exactly one wins it.
                    return repository.reclaimStale(entity.getId(), now, staleBefore, now.plus(DEFAULT_TTL)) == 1
                            ? IdempotencyResult.newExecution()
                            : IdempotencyResult.conflict("Key currently in processing");
                } else {
                    entity.setStatus("PROCESSING");
                    entity.setRequestHash(requestHash);
                    entity.setCreatedAt(now);
                    entity.setExpiresAt(now.plus(DEFAULT_TTL));
                    repository.saveAndFlush(entity);
                    return IdempotencyResult.newExecution();
                }
            }

            try {
                IdempotencyKeyEntity entity = IdempotencyKeyEntity.builder()
                        .id(UUID.randomUUID().toString())
                        .userId(userId)
                        .idempotencyKey(key)
                        .requestHash(requestHash)
                        .status("PROCESSING")
                        .createdAt(now)
                        .expiresAt(now.plus(DEFAULT_TTL))
                        .build();
                repository.saveAndFlush(entity);
                return IdempotencyResult.newExecution();
            } catch (DataIntegrityViolationException ex) {
                status.setRollbackOnly();
                return IdempotencyResult.conflict("Concurrent insert race");
            }
        });
    }

    public Optional<IdempotencyKeyEntity> findKey(String userId, String key) {
        return requiresNewTx.execute(status -> repository.findByUserIdAndIdempotencyKey(userId, key));
    }

    public void recordSuccess(String userId, String key, String requestHash, int responseStatus, String responseBody) {
        requiresNewTx.executeWithoutResult(status -> {
            repository.findByUserIdAndIdempotencyKey(userId, key).ifPresent(entity -> {
                entity.setStatus("COMPLETED");
                entity.setResponseStatus(responseStatus);
                entity.setResponseBody(responseBody);
                repository.saveAndFlush(entity);
            });
        });
    }

    public void recordFailure(String userId, String key) {
        requiresNewTx.executeWithoutResult(status -> {
            repository.findByUserIdAndIdempotencyKey(userId, key).ifPresent(repository::delete);
        });
    }

    public int purgeExpiredKeys(Instant cutoff) {
        Integer count = requiresNewTx.execute(status -> repository.deleteByExpiresAtBefore(cutoff));
        return count != null ? count : 0;
    }
}

