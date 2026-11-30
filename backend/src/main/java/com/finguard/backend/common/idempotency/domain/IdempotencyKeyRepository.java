package com.finguard.backend.common.idempotency.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;

@Repository
public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKeyEntity, String> {

    Optional<IdempotencyKeyEntity> findByUserIdAndIdempotencyKey(String userId, String idempotencyKey);

    @Modifying
    @Query("DELETE FROM IdempotencyKeyEntity e WHERE e.expiresAt < :cutoff")
    int deleteByExpiresAtBefore(@Param("cutoff") Instant cutoff);

    @Modifying
    @Query("UPDATE IdempotencyKeyEntity e SET e.createdAt = :now, e.expiresAt = :expiresAt "
            + "WHERE e.id = :id AND e.status = 'PROCESSING' AND e.createdAt < :staleBefore")
    int reclaimStale(@Param("id") String id, @Param("now") Instant now,
                     @Param("staleBefore") Instant staleBefore, @Param("expiresAt") Instant expiresAt);
}

