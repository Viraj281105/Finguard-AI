package com.finguard.backend.common.idempotency.service;

/**
 * Result of evaluating an incoming {@code Idempotency-Key} (S1-04, 04 §3).
 */
public record IdempotencyResult(
        Type type,
        Integer responseStatus,
        String responseBody,
        String message
) {
    public enum Type {
        NEW_EXECUTION,
        REPLAY,
        MISMATCH,
        CONFLICT
    }

    public static IdempotencyResult newExecution() {
        return new IdempotencyResult(Type.NEW_EXECUTION, null, null, null);
    }

    public static IdempotencyResult replay(int status, String body) {
        return new IdempotencyResult(Type.REPLAY, status, body, null);
    }

    public static IdempotencyResult mismatch(String message) {
        return new IdempotencyResult(Type.MISMATCH, null, null, message);
    }

    public static IdempotencyResult conflict(String message) {
        return new IdempotencyResult(Type.CONFLICT, null, null, message);
    }

    public boolean isNewExecution() {
        return type == Type.NEW_EXECUTION;
    }

    public boolean isReplay() {
        return type == Type.REPLAY;
    }

    public boolean isMismatch() {
        return type == Type.MISMATCH;
    }

    public boolean isConflict() {
        return type == Type.CONFLICT;
    }
}

